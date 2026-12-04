package dev.vhyng.virtualengine.runtime

import dev.vhyng.virtualengine.api.EngineErrorCode
import dev.vhyng.virtualengine.api.EngineException
import java.io.File
import net.dongliu.apk.parser.ApkFile

/**
 * Launch entry resolution over the structured manifest view in [ManifestParser].
 *
 * This is the only place that decides which component starts a guest. The same parse
 * result is persisted by [ArchiveComponents] so a cache hit and a first install agree.
 */
object LauncherActivity {
    fun resolve(apk: File, fallback: String?, enabled: ((String, Boolean) -> Boolean)? = null): String =
        summary(apk).entryClass(enabled) ?: fallback
            ?: throw EngineException(EngineErrorCode.UNSUPPORTED, "清单里没有可启动的 Activity")

    /** Declared MAIN/LAUNCHER component names, including ones the manifest marks disabled. */
    fun launcherNames(apk: File): Set<String> = summary(apk).launcherNames

    fun launcherNamesFromManifest(xml: String): Set<String> = parse(xml).launcherNames

    fun fromManifest(xml: String, enabled: ((String, Boolean) -> Boolean)? = null): String? =
        parse(xml).entryClass(enabled)

    fun summary(apk: File): ManifestComponents =
        ApkFile(apk).use { parse(it.manifestXml) }

    fun parse(xml: String): ManifestComponents = ManifestParser.parse(xml)
}
