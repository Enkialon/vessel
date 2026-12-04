package dev.vhyng.virtualengine.host

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import com.android.apksig.ApkVerifier
import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import dev.vhyng.virtualengine.api.EngineJson
import dev.vhyng.virtualengine.api.InstallResult
import dev.vhyng.virtualengine.runtime.ArchiveComponents
import dev.vhyng.virtualengine.runtime.LauncherActivity
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

internal class AndroidApkSource(internal val context: Context) {
    fun open(uri: Uri) = context.contentResolver.openInputStream(uri)
        ?: throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "无法读取选择的 APK")

    fun openAsset(name: String) = context.assets.open(name)

    val packageManager: PackageManager = context.packageManager
}

internal object ApkInstalls {
    const val ENTRY_META = "dev.vhyng.virtualengine.entrypoint"

    fun installUris(native: NativeGateway, source: AndroidApkSource, spaceId: Long, uris: List<Uri>): InstallResult {
        if (uris.isEmpty()) {
            throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "至少选择一个 APK")
        }
        return installStreams(native, source, spaceId, uris.map { uri -> { source.open(uri) } })
    }

    fun installAsset(native: NativeGateway, source: AndroidApkSource, spaceId: Long, asset: String): InstallResult {
        return installStreams(native, source, spaceId, listOf { source.openAsset(asset) })
    }

    private fun installStreams(
        native: NativeGateway,
        source: AndroidApkSource,
        spaceId: Long,
        openers: List<() -> java.io.InputStream>,
    ): InstallResult {
        val ticket = native.beginStaging(spaceId)
        try {
            openers.forEachIndexed { index, open ->
                val name = if (index == 0) "base.apk" else "split-${index - 1}.apk"
                val dest = File(native.stagingFile(ticket, name))
                open().use { input -> dest.outputStream().use { output -> input.copyTo(output) } }
                if (dest.length() <= 0L) {
                    throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "$name 是空文件")
                }
            }
            native.inspectStaged(ticket)
            val base = File(native.stagingFile(ticket, "base.apk"))
            val baseSigner = verifySignature(base)
            val baseInfo = readComponents(source.packageManager, base)
            if (!baseInfo.sharedUserId.isNullOrBlank()) {
                throw EngineException(EngineErrorCode.UNSUPPORTED, "sharedUserId 不在支持范围内")
            }
            for (index in 1 until openers.size) {
                val split = File(native.stagingFile(ticket, "split-${index - 1}.apk"))
                val signer = verifySignature(split)
                if (signer != baseSigner) {
                    throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "分包签名与 base.apk 不一致")
                }
                val splitInfo = readArchive(source.packageManager, split)
                if (splitInfo.packageName != baseInfo.packageName) {
                    throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "分包包名与 base.apk 不一致")
                }
            }
            writeIcon(source.packageManager, baseInfo, File(native.stagingFile(ticket, "icon.png")))
            val metadata = JSONObject()
                .put("versionCode", baseInfo.longVersionCode)
                .put("signerDigest", baseSigner)
                .put("abi", "arm64-v8a")
                .put("minSdk", baseInfo.applicationInfo?.minSdkVersion?.takeIf { it > 0 } ?: 1)
            metadata.putNullable("versionName", baseInfo.versionName)
            metadata.putNullable("label", baseInfo.applicationInfo?.loadLabel(source.packageManager)?.toString())
            // One structured parse feeds both the launch metadata and the component
            // cache, so a later cache hit selects the same entry.
            val manifest = runCatching { LauncherActivity.summary(base) }.getOrNull()
            val declared = baseInfo.activities?.firstOrNull()?.name
            val launcher = manifest?.entryClass() ?: declared
            val launcherNames = manifest?.launcherNames ?: emptySet()
            ArchiveComponents.write(baseInfo, launcherNames, File(native.stagingFile(ticket, ArchiveComponents.FILE_NAME)))
            metadata.putNullable("entryClass", baseInfo.applicationInfo?.metaData?.getString(ENTRY_META))
            metadata.putNullable("activityClass", launcher ?: declared)
            val json = native.commitInstall(spaceId, ticket, baseInfo.packageName, metadata.toString())
            val result = EngineJson.decodeInstall(json)
            val published = File(
                source.context.filesDir,
                "virtual-engine/catalog/${result.revisionId}/base.apk",
            )
            DexPreparer.prepare(published)
            return result
        } catch (error: Throwable) {
            runCatching { native.abortStaging(ticket) }
            throw error
        }
    }

    private fun verifySignature(apk: File): String {
        val result = ApkVerifier.Builder(apk).build().verify()
        if (!result.isVerified) {
            val detail = result.errors.joinToString("; ") { it.toString() }.ifBlank { "signature rejected" }
            throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "APK 签名校验失败：$detail")
        }
        val certificate = result.signerCertificates.firstOrNull()
            ?: throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "APK 没有签名证书")
        val digest = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun readComponents(packageManager: PackageManager, apk: File) =
        packageManager.getPackageArchiveInfo(
            apk.absolutePath,
            PackageManager.GET_META_DATA or PackageManager.GET_ACTIVITIES or PackageManager.GET_PROVIDERS or
                PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_PERMISSIONS or
                PackageManager.MATCH_DISABLED_COMPONENTS,
        )?.also { info ->
            info.applicationInfo?.apply {
                sourceDir = apk.absolutePath
                publicSourceDir = apk.absolutePath
            }
        } ?: throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "无法解析 APK 清单")

    private fun readArchive(packageManager: PackageManager, apk: File) =
        packageManager.getPackageArchiveInfo(
            apk.absolutePath,
            PackageManager.GET_META_DATA or PackageManager.GET_ACTIVITIES,
        )?.also { info ->
            info.applicationInfo?.apply {
                sourceDir = apk.absolutePath
                publicSourceDir = apk.absolutePath
            }
        } ?: throw EngineException(EngineErrorCode.INVALID_ARGUMENT, "无法解析 APK 清单")

    private fun writeIcon(packageManager: PackageManager, info: android.content.pm.PackageInfo, dest: File) {
        runCatching {
            val appInfo = info.applicationInfo ?: return
            val drawable = packageManager.getApplicationIcon(appInfo)
            val bitmap = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                drawable.bitmap
            } else {
                val width = drawable.intrinsicWidth.coerceAtLeast(1)
                val height = drawable.intrinsicHeight.coerceAtLeast(1)
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bitmap ->
                    val canvas = Canvas(bitmap)
                    drawable.setBounds(0, 0, canvas.width, canvas.height)
                    drawable.draw(canvas)
                }
            }
            dest.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.onFailure {
            dest.delete()
        }
    }
}

private fun JSONObject.putNullable(key: String, value: String?) {
    if (value.isNullOrBlank()) {
        put(key, JSONObject.NULL)
    } else {
        put(key, value)
    }
}
