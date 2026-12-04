package dev.vhyng.virtualengine

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dev.vhyng.virtualengine.api.AppHandle
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.InstalledApp
import dev.vhyng.virtualengine.api.VirtualSpace
import dev.vhyng.virtualengine.databinding.ActivitySpaceHomeBinding
import dev.vhyng.virtualengine.databinding.ItemSpaceRowBinding
import dev.vhyng.virtualengine.databinding.SheetAppActionsBinding
import dev.vhyng.virtualengine.host.HostOrchestrator
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * User-facing home: the imported apps of one space as an icon grid, with import,
 * launch and uninstall driven from the grid itself. Engine details stay in the
 * developer console, which has no entry point here.
 */
class SpaceHomeActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySpaceHomeBinding
    private lateinit var engine: HostOrchestrator
    private var spaces: List<VirtualSpace> = emptyList()
    private var selectedId: Long? = null
    private var loadGeneration = 0
    private var launching = false
    private var installing = false

    private val apkPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) installApk(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySpaceHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.mainContent.padForSystemBars()
        binding.drawerPanel.padForSystemBars()
        engine = HostOrchestrator(applicationContext)
        selectedId = savedInstanceState
            ?.getLong(STATE_SELECTED_SPACE, -1L)
            ?.takeIf { it >= 0L }

        binding.menuButton.setOnClickListener { toggleDrawer() }
        binding.createSpaceAction.setOnClickListener { createSpace() }
        binding.aboutAction.setOnClickListener {
            closeDrawer()
            startActivity(Intent(this, AboutActivity::class.java))
        }
        binding.addAppButton.setOnClickListener { pickApk() }
        binding.emptyActionButton.setOnClickListener { pickApk() }

        lifecycleScope.launch {
            withContext(Dispatchers.IO) { engine.prepareInstalledCode() }
        }
    }

    override fun onResume() {
        super.onResume()
        reloadSpaces()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        selectedId?.let { outState.putLong(STATE_SELECTED_SPACE, it) }
    }

    private fun reloadSpaces() {
        val generation = ++loadGeneration
        showLoading(true)
        lifecycleScope.launch {
            try {
                GuestErrorLog.collect(applicationContext)
                val listed = engine.listSpaces()
                if (generation != loadGeneration) return@launch
                spaces = listed
                val current = selectedId?.takeIf { id -> listed.any { it.id == id } }
                    ?: listed.maxByOrNull { it.id }?.id
                if (GuestRuntimeOptions.needsLegacyNativeDefaultsMigration(applicationContext)) {
                    val installed = listed.map { space -> engine.listInstalled(space.id) }.flatten()
                    if (generation != loadGeneration) return@launch
                    GuestRuntimeOptions.migrateLegacyNativeDefaults(
                        applicationContext,
                        installed.map { app -> app.spaceId to app.packageName },
                    )
                }
                selectedId = current
                renderDrawer()
                if (current == null) {
                    showLoading(false)
                    showEmpty(R.string.space_empty_title, R.string.space_empty_detail)
                } else {
                    loadApps(current)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                if (generation != loadGeneration) return@launch
                showLoading(false)
                snack(getString(R.string.spaces_load_failed, reason(error)))
            }
        }
    }

    private fun loadApps(spaceId: Long) {
        val generation = ++loadGeneration
        binding.appGrid.removeAllViews()
        hideEmpty()
        showLoading(true)
        lifecycleScope.launch {
            try {
                val apps = engine.listInstalled(spaceId)
                val icons = withContext(Dispatchers.IO) {
                    apps.map { app -> app.iconPath?.let(::decodeIcon) }
                }
                if (generation != loadGeneration || selectedId != spaceId) return@launch
                showLoading(false)
                if (apps.isEmpty()) {
                    showEmpty(R.string.apps_empty_title, R.string.apps_empty_detail)
                } else {
                    bindApps(apps, icons)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                if (generation != loadGeneration) return@launch
                showLoading(false)
                snack(getString(R.string.apps_load_failed, reason(error)))
            }
        }
    }

    private fun bindApps(
        apps: List<InstalledApp>,
        icons: List<Bitmap?>,
        laidOut: Boolean = false,
    ) {
        if (binding.appGrid.width == 0 && !laidOut) {
            val generation = loadGeneration
            binding.appGrid.post {
                if (generation == loadGeneration) bindApps(apps, icons, laidOut = true)
            }
            return
        }
        binding.appGrid.removeAllViews()
        val span = binding.appGrid.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val columns = (span / dp(88)).coerceIn(4, 6)
        binding.appGrid.columnCount = columns
        val usable = span - binding.appGrid.paddingStart - binding.appGrid.paddingEnd
        val cellWidth = usable / columns
        apps.forEachIndexed { index, app ->
            val cell = layoutInflater.inflate(R.layout.item_space_app, binding.appGrid, false)
            val label = app.label ?: app.packageName
            cell.findViewById<TextView>(R.id.appLabel).text = label
            val icon = cell.findViewById<ImageView>(R.id.appIcon)
            val bitmap = icons.getOrNull(index)
            if (bitmap != null) {
                icon.setImageBitmap(bitmap)
            } else {
                icon.setImageResource(R.drawable.ic_launcher)
            }
            icon.contentDescription = label
            cell.setOnClickListener { launch(app) }
            cell.setOnLongClickListener {
                showAppActions(app, bitmap)
                true
            }
            binding.appGrid.addView(cell, GridLayout.LayoutParams().apply {
                width = cellWidth
                height = GridLayout.LayoutParams.WRAP_CONTENT
            })
        }
    }

    private fun pickApk() {
        if (installing) return
        apkPicker.launch(arrayOf(APK_MIME))
    }

    private fun installApk(uri: Uri) {
        if (installing) return
        installing = true
        showLoading(true)
        lifecycleScope.launch {
            try {
                val spaceId = ensureSpace()
                val result = engine.installApks(spaceId, listOf(uri))
                selectedId = spaceId
                snack(getString(R.string.import_done, result.packageName))
                reloadSpaces()
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                showLoading(false)
                snack(getString(R.string.import_failed, reason(error)))
            } catch (error: Throwable) {
                showLoading(false)
                snack(getString(R.string.import_failed, reason(error)))
            } finally {
                installing = false
            }
        }
    }

    private suspend fun ensureSpace(): Long {
        selectedId?.let { id -> if (spaces.any { it.id == id }) return id }
        val listed = engine.listSpaces()
        spaces = listed
        val existing = listed.maxByOrNull { it.id }
        if (existing != null) {
            selectedId = existing.id
            renderDrawer()
            return existing.id
        }
        val name = getString(R.string.space_name_format, listed.size + 1)
        val id = engine.createSpace(name)
        selectedId = id
        return id
    }

    private fun launch(app: InstalledApp) {
        if (launching) return
        launching = true
        lifecycleScope.launch {
            try {
                val descriptor = engine.prepareLaunch(AppHandle(app.spaceId, app.packageName))
                try {
                    GuestTasks.open(
                        this@SpaceHomeActivity,
                        descriptor,
                        app.iconPath,
                        app.label ?: app.packageName,
                        GuestRuntimeOptions.isLegacyNativeEnabled(
                            applicationContext,
                            app.spaceId,
                            app.packageName,
                        ),
                    )
                } catch (error: Throwable) {
                    engine.cancelLaunch(descriptor.slotId, descriptor.generation)
                    snack(getString(R.string.launch_failed, reason(error)))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                if (error.code == EngineErrorCode.CONFLICT && error.message?.contains("no free slot") == true) {
                    snack(getString(R.string.guest_slots_full))
                } else {
                    snack(getString(R.string.launch_failed, reason(error)))
                }
            } finally {
                launching = false
            }
        }
    }

    private fun showAppActions(app: InstalledApp, icon: Bitmap?) {
        val dialog = BottomSheetDialog(this)
        val sheet = SheetAppActionsBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)
        val label = app.label ?: app.packageName
        if (icon != null) {
            sheet.sheetAppIcon.setImageBitmap(icon)
        } else {
            sheet.sheetAppIcon.setImageResource(R.drawable.ic_launcher)
        }
        sheet.sheetAppIcon.contentDescription = label
        sheet.sheetAppLabel.text = label
        sheet.sheetAppPackage.text = app.packageName
        val version = app.versionName ?: app.versionCode.toString()
        val spaceName = spaces.firstOrNull { it.id == app.spaceId }?.name
        sheet.sheetAppMeta.text = if (spaceName != null) {
            getString(R.string.app_meta, version, spaceName)
        } else {
            getString(R.string.app_version, version)
        }
        sheet.openAppAction.setOnClickListener {
            dialog.dismiss()
            launch(app)
        }
        sheet.stopAppAction.setOnClickListener {
            dialog.dismiss()
            lifecycleScope.launch {
                try {
                    val launch = engine.stopGuest(AppHandle(app.spaceId, app.packageName))
                    if (launch == null) {
                        snack(getString(R.string.guest_not_running))
                    } else {
                        GuestTasks.remove(this@SpaceHomeActivity, launch)
                    }
                } catch (error: EngineException) {
                    snack(getString(R.string.guest_stop_failed, reason(error)))
                }
            }
        }
        sheet.runtimeOptionsAction.setOnClickListener {
            dialog.dismiss()
            startActivity(
                Intent(this, GuestRuntimeOptionsActivity::class.java)
                    .putExtra(GuestRuntimeOptionsActivity.EXTRA_SPACE_ID, app.spaceId)
                    .putExtra(GuestRuntimeOptionsActivity.EXTRA_PACKAGE_NAME, app.packageName)
                    .putExtra(GuestRuntimeOptionsActivity.EXTRA_LABEL, app.label)
                    .putExtra(GuestRuntimeOptionsActivity.EXTRA_ICON, app.iconPath),
            )
        }
        sheet.uninstallAppAction.setOnClickListener {
            dialog.dismiss()
            confirmUninstall(app)
        }
        dialog.show()
    }

    private fun confirmUninstall(app: InstalledApp) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.uninstall_title, app.label ?: app.packageName))
            .setMessage(R.string.uninstall_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.uninstall_confirm) { _, _ -> uninstall(app) }
            .show()
    }

    private fun uninstall(app: InstalledApp) {
        val label = app.label ?: app.packageName
        lifecycleScope.launch {
            try {
                engine.uninstall(AppHandle(app.spaceId, app.packageName), false)
                snack(getString(R.string.uninstall_done, label))
                reloadSpaces()
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                snack(getString(R.string.uninstall_failed, reason(error)))
            }
        }
    }

    private fun toggleDrawer() {
        if (binding.drawerLayout.isDrawerOpen(binding.drawerPanel)) {
            binding.drawerLayout.closeDrawer(binding.drawerPanel)
        } else {
            binding.drawerLayout.openDrawer(binding.drawerPanel)
        }
    }

    private fun closeDrawer() {
        if (binding.drawerLayout.isDrawerOpen(binding.drawerPanel)) {
            binding.drawerLayout.closeDrawer(binding.drawerPanel)
        }
    }

    private fun renderDrawer() {
        binding.spaceList.removeAllViews()
        binding.spaceListEmpty.visibility = if (spaces.isEmpty()) View.VISIBLE else View.GONE
        spaces.forEach { space ->
            val row = ItemSpaceRowBinding.inflate(layoutInflater, binding.spaceList, false)
            row.spaceName.text = space.name
            row.spaceSelected.visibility = if (space.id == selectedId) View.VISIBLE else View.INVISIBLE
            row.root.setOnClickListener { selectSpace(space) }
            row.deleteSpaceButton.setOnClickListener { confirmDeleteSpace(space) }
            binding.spaceList.addView(row.root)
        }
    }

    private fun selectSpace(space: VirtualSpace) {
        closeDrawer()
        if (selectedId == space.id) return
        selectedId = space.id
        renderDrawer()
        loadApps(space.id)
    }

    private fun createSpace() {
        lifecycleScope.launch {
            try {
                val listed = engine.listSpaces()
                val name = getString(R.string.space_name_format, listed.size + 1)
                val id = engine.createSpace(name)
                selectedId = id
                snack(getString(R.string.space_created, name))
                reloadSpaces()
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                snack(getString(R.string.space_create_failed, reason(error)))
            }
        }
    }

    private fun confirmDeleteSpace(space: VirtualSpace) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.space_delete_title, space.name))
            .setMessage(R.string.space_delete_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ -> deleteSpace(space) }
            .show()
    }

    private fun deleteSpace(space: VirtualSpace) {
        lifecycleScope.launch {
            try {
                engine.deleteSpace(space.id)
                if (selectedId == space.id) selectedId = null
                snack(getString(R.string.space_deleted, space.name))
                reloadSpaces()
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                snack(getString(R.string.space_delete_failed, reason(error)))
            }
        }
    }

    private fun showLoading(loading: Boolean) {
        binding.loadProgress.visibility = if (loading) View.VISIBLE else View.GONE
    }

    private fun showEmpty(@StringRes title: Int, @StringRes detail: Int) {
        binding.emptyState.visibility = View.VISIBLE
        binding.emptyTitle.setText(title)
        binding.emptyDetail.setText(detail)
        binding.emptyActionButton.visibility = View.VISIBLE
    }

    private fun hideEmpty() {
        binding.emptyState.visibility = View.GONE
    }

    private fun snack(message: String) {
        Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG)
            .setAnchorView(binding.addAppButton)
            .show()
    }

    private fun reason(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName

    private fun decodeIcon(path: String): Bitmap? {
        val file = File(path)
        if (!file.isFile) return null
        return BitmapFactory.decodeFile(file.absolutePath)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val APK_MIME = "application/vnd.android.package-archive"
        const val STATE_SELECTED_SPACE = "selected_space"
    }
}
