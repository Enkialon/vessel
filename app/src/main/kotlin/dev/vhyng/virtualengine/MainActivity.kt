package dev.vhyng.virtualengine

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.system.Os
import android.system.OsConstants
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import dev.vhyng.virtualengine.api.AppHandle
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.EngineIdentity
import dev.vhyng.virtualengine.api.InstallResult
import dev.vhyng.virtualengine.api.InstalledApp
import dev.vhyng.virtualengine.api.ProbeKind
import dev.vhyng.virtualengine.api.VirtualSpace
import dev.vhyng.virtualengine.databinding.ActivityMainBinding
import dev.vhyng.virtualengine.host.HostOrchestrator
import dev.vhyng.virtualengine.host.stub.GuestStubActivity
import dev.vhyng.virtualengine.host.stub.GuestStubActivity0
import dev.vhyng.virtualengine.host.stub.GuestStubActivity1
import dev.vhyng.virtualengine.host.stub.GuestStubActivity2
import dev.vhyng.virtualengine.host.stub.GuestStubActivity3
import dev.vhyng.virtualengine.runtime.GuestLoadGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Developer console. It deliberately has no launcher entry and no link from the
 * user-facing UI; start it explicitly with adb when debugging the engine.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var engine: HostOrchestrator
    private var lastPackage: String? = null

    private val openApk = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            installIntoLatest { spaceId -> engine.installApks(spaceId, uris) }
        }
    }

    private val stubLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        binding.stubText.text = if (result.resultCode == RESULT_OK && data != null) {
            val slot = data.getIntExtra(GuestStubActivity.EXTRA_SLOT, -1)
            val process = data.getStringExtra(GuestStubActivity.EXTRA_PROCESS)
            val pid = data.getIntExtra(GuestStubActivity.EXTRA_PID, -1)
            "slot=$slot\nprocess=$process\npid=$pid"
        } else {
            "stub 未返回结果，code=${result.resultCode}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForSystemBars()
        engine = HostOrchestrator(applicationContext)
        binding.versionText.text = getString(R.string.debug_version, BuildConfig.VERSION_NAME)
        binding.platformText.text = platformSummary()
        binding.runtimeText.text = GuestLoadGate.status()
        binding.refreshButton.setOnClickListener { refreshHandshake() }
        binding.probeErrorButton.setOnClickListener { runProbe(ProbeKind.ERROR) }
        binding.probePanicButton.setOnClickListener { runProbe(ProbeKind.PANIC) }
        binding.guest0Button.setOnClickListener { launchStub(GuestStubActivity0::class.java) }
        binding.guest1Button.setOnClickListener { launchStub(GuestStubActivity1::class.java) }
        binding.guest2Button.setOnClickListener { launchStub(GuestStubActivity2::class.java) }
        binding.guest3Button.setOnClickListener { launchStub(GuestStubActivity3::class.java) }
        binding.createSpaceButton.setOnClickListener { createSpace() }
        binding.deleteSpaceButton.setOnClickListener { deleteLatestSpace() }
        binding.installFileButton.setOnClickListener {
            openApk.launch(arrayOf("application/vnd.android.package-archive"))
        }
        binding.launchAppButton.setOnClickListener { launchLatestApp() }
        binding.uninstallAppButton.setOnClickListener { uninstallLatestApp() }
        refreshHandshake()
        refreshSpaces()
        refreshApps()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { engine.prepareInstalledCode() }
        }
    }

    private fun createSpace() {
        lifecycleScope.launch {
            binding.spaceText.setText(R.string.spaces_pending)
            binding.spaceText.text = try {
                val name = getString(R.string.space_name_format, engine.listSpaces().size + 1)
                val id = engine.createSpace(name)
                "已创建 id=$id\n${renderSpaces(engine.listSpaces())}"
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                "创建失败\ncode=${error.code}\n${error.message}"
            }
        }
    }

    private fun deleteLatestSpace() {
        lifecycleScope.launch {
            binding.spaceText.text = try {
                val target = engine.listSpaces().maxByOrNull { it.id }
                if (target == null) {
                    getString(R.string.spaces_empty)
                } else {
                    engine.deleteSpace(target.id)
                    "已删除 id=${target.id}\n${renderSpaces(engine.listSpaces())}"
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                "删除失败\ncode=${error.code}\n${error.message}"
            }
        }
    }

    private fun installIntoLatest(install: suspend (Long) -> InstallResult) {
        lifecycleScope.launch {
            binding.appText.setText(R.string.apps_pending)
            binding.appText.text = try {
                val space = engine.listSpaces().maxByOrNull { it.id }
                if (space == null) {
                    getString(R.string.spaces_empty)
                } else {
                    val result = install(space.id)
                    lastPackage = result.packageName
                    renderApps(space.id, "已安装 ${result.packageName}。点「启动最后安装的应用」。它不会出现在系统桌面。")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                "安装失败\ncode=${error.code}\n${error.message}"
            } catch (error: Throwable) {
                "安装失败\n${error.javaClass.simpleName}: ${error.message}"
            }
        }
    }

    private fun launchLatestApp() {
        lifecycleScope.launch {
            binding.appText.text = try {
                val space = engine.listSpaces().maxByOrNull { it.id }
                if (space == null) {
                    getString(R.string.spaces_empty)
                } else {
                    launchInstalled(space.id)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                "启动失败\ncode=${error.code}\n${error.message}"
            }
        }
    }

    private suspend fun launchInstalled(spaceId: Long): String {
        val installed = engine.listInstalled(spaceId)
        val packageName = lastPackage ?: installed.lastOrNull()?.packageName
        if (packageName == null) {
            return "这个空间里还没有 APK。"
        }
        val app = installed.lastOrNull { it.packageName == packageName }
        val descriptor = engine.prepareLaunch(AppHandle(spaceId, packageName))
        val activity = stubClass(descriptor.slotId)
        return try {
            stubLauncher.launch(
                Intent(this, activity)
                    .putExtra(GuestStubActivity.EXTRA_SLOT, descriptor.slotId)
                    .putExtra(GuestStubActivity.EXTRA_GENERATION, descriptor.generation)
                    .putExtra(GuestStubActivity.EXTRA_ICON, app?.iconPath)
                    .putExtra(GuestStubActivity.EXTRA_LABEL, app?.label ?: packageName),
            )
            "已交给 slot=${descriptor.slotId}\n$packageName"
        } catch (error: Throwable) {
            engine.cancelLaunch(descriptor.slotId, descriptor.generation)
            "启动失败，已取消租约\n${error.javaClass.simpleName}: ${error.message}"
        }
    }

    private fun uninstallLatestApp() {
        lifecycleScope.launch {
            binding.appText.text = try {
                val space = engine.listSpaces().maxByOrNull { it.id }
                if (space == null) {
                    getString(R.string.spaces_empty)
                } else {
                    val packageName = lastPackage ?: engine.listInstalled(space.id).lastOrNull()?.packageName
                    if (packageName == null) {
                        "这个空间里还没有 APK。"
                    } else {
                        val result = engine.uninstall(AppHandle(space.id, packageName), false)
                        if (lastPackage == packageName) lastPackage = null
                        "已卸载 $packageName\nremoved=${result.removed} dataDeleted=${result.dataDeleted} revisionRetained=${result.revisionRetained}\n${renderApps(space.id, "")}"
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                "卸载失败\ncode=${error.code}\n${error.message}"
            }
        }
    }

    private fun refreshApps() {
        lifecycleScope.launch {
            binding.appText.text = try {
                val space = engine.listSpaces().maxByOrNull { it.id }
                if (space == null) getString(R.string.spaces_empty) else renderApps(space.id, "")
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                "读取安装记录失败\ncode=${error.code}\n${error.message}"
            }
        }
    }

    private suspend fun renderApps(spaceId: Long, prefix: String): String {
        val apps = engine.listInstalled(spaceId)
        val body = if (apps.isEmpty()) {
            "空间 $spaceId 还没有安装记录。"
        } else {
            apps.joinToString("\n") { app -> renderApp(app) }
        }
        return if (prefix.isBlank()) body else "$prefix\n$body"
    }

    private fun renderApp(app: InstalledApp): String {
        val label = app.label ?: app.packageName
        val version = app.versionName ?: app.versionCode.toString()
        return "$label $version\n${app.packageName}\nspace=${app.spaceId}"
    }

    private fun stubClass(slotId: Int): Class<out GuestStubActivity> = when (slotId) {
        0 -> GuestStubActivity0::class.java
        1 -> GuestStubActivity1::class.java
        2 -> GuestStubActivity2::class.java
        3 -> GuestStubActivity3::class.java
        else -> throw IllegalArgumentException("slot $slotId")
    }

    private fun refreshSpaces() {
        lifecycleScope.launch {
            binding.spaceText.text = try {
                renderSpaces(engine.listSpaces())
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                "读取空间失败\ncode=${error.code}\n${error.message}"
            }
        }
    }

    private fun renderSpaces(spaces: List<VirtualSpace>): String {
        if (spaces.isEmpty()) {
            return getString(R.string.spaces_empty)
        }
        return spaces.joinToString("\n") { space ->
            "id=${space.id} ${space.name} ${space.state}"
        }
    }

    private fun launchStub(activityClass: Class<out GuestStubActivity>) {
        stubLauncher.launch(Intent(this, activityClass))
    }

    private fun refreshHandshake() {
        binding.handshakeText.setText(R.string.handshake_pending)
        lifecycleScope.launch {
            binding.handshakeText.text = try {
                renderIdentity(engine.handshake())
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                "握手失败\ncode=${error.code}\n${error.message}"
            } catch (error: Throwable) {
                "握手失败\n${error.javaClass.simpleName}: ${error.message}"
            }
        }
    }

    private fun runProbe(kind: ProbeKind) {
        lifecycleScope.launch {
            binding.probeText.text = try {
                val value = engine.probeNative(kind)
                "kind=${kind.wire}\nresult=$value"
            } catch (error: CancellationException) {
                throw error
            } catch (error: EngineException) {
                "kind=${kind.wire}\ncode=${error.code}\n${error.message}"
            } catch (error: Throwable) {
                "kind=${kind.wire}\n${error.javaClass.simpleName}: ${error.message}"
            }
        }
    }

    private fun renderIdentity(identity: EngineIdentity): String = buildString {
        appendLine("core ${identity.coreVersion}")
        appendLine("abi ${identity.abi}")
        appendLine("backend ${identity.primaryBackend}")
        appendLine("capabilities ${identity.capabilities.joinToString(", ")}")
        identity.backends.forEach { backend ->
            appendLine("${backend.backend} ${backend.status}")
            appendLine(backend.reason)
        }
    }.trimEnd()

    private fun platformSummary(): String {
        val pageSize = Os.sysconf(OsConstants._SC_PAGESIZE)
        return buildString {
            appendLine("SDK ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
            appendLine("设备 ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("ABI ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            append("页面大小 $pageSize")
        }
    }
}
