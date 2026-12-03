package dev.vhyng.virtualengine.runtime

import java.io.File
import net.dongliu.apk.parser.ApkFile

object LauncherActivity {
    fun resolve(apk: File, fallback: String?, enabled: ((String, Boolean) -> Boolean)? = null): String {
        val xml = ApkFile(apk).use { it.manifestXml }
        return fromManifest(xml, enabled) ?: fallback ?: throw IllegalArgumentException("清单里没有可启动的 Activity")
    }

    /** Declared MAIN/LAUNCHER component names, including ones the manifest marks disabled. */
    fun launcherNames(apk: File): Set<String> = ApkFile(apk).use { launcherNamesFromManifest(it.manifestXml) }

    fun launcherNamesFromManifest(xml: String): Set<String> {
        val packageName = Regex("""\bpackage="([^"]+)"""").find(xml)?.groupValues?.get(1)
        val names = linkedSetOf<String>()
        for (block in activityBlocks(xml)) {
            val header = block.substringBefore('>')
            val declared = Regex("""android:name="([^"]+)"""").find(header)?.groupValues?.get(1) ?: continue
            val launcher = block.contains("android.intent.action.MAIN") &&
                block.contains("android.intent.category.LAUNCHER")
            if (launcher) names += qualify(packageName, declared)
        }
        return names
    }

    fun fromManifest(xml: String, enabled: ((String, Boolean) -> Boolean)? = null): String? {
        val packageName = Regex("""\bpackage="([^"]+)"""").find(xml)?.groupValues?.get(1)
        var chosen: String? = null
        for (block in activityBlocks(xml)) {
            val header = block.substringBefore('>')
            val manifestEnabled = !Regex("""android:enabled="false"""").containsMatchIn(header)
            val declared = Regex("""android:name="([^"]+)"""").find(header)?.groupValues?.get(1) ?: continue
            if (!(enabled?.invoke(qualify(packageName, declared), manifestEnabled) ?: manifestEnabled)) continue
            val attribute = if (header.startsWith("<activity-alias")) "targetActivity" else "name"
            val raw = Regex("""android:$attribute="([^"]+)"""").find(header)?.groupValues?.get(1) ?: continue
            val name = qualify(packageName, raw)
            val launcher = block.contains("android.intent.action.MAIN") &&
                block.contains("android.intent.category.LAUNCHER")
            if (launcher) return name
            if (chosen == null) chosen = name
        }
        return chosen
    }

    private fun activityBlocks(xml: String): List<String> {
        val blocks = mutableListOf<String>()
        // The attributes must be consumed lazily. A greedy [^>]* eats the '/' of a
        // self-closing <activity .../>, so the /> branch can never match and the
        // following element's body (often including its MAIN/LAUNCHER filter) is
        // folded into this block.
        val pattern = Regex("""<(activity-alias|activity)(?=[\s/>])[^>]*?(?:/>|>[\s\S]*?</\1\s*>)""")
        pattern.findAll(xml).forEach { blocks += it.value }
        return blocks
    }

    private fun qualify(packageName: String?, raw: String): String {
        if (packageName.isNullOrBlank()) return raw
        return when {
            raw.startsWith(".") -> packageName + raw
            raw.contains('.') -> raw
            else -> "$packageName.$raw"
        }
    }
}
