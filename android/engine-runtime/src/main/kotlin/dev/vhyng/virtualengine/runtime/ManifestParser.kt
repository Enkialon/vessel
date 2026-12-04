package dev.vhyng.virtualengine.runtime

import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * Structured manifest view for launch resolution.
 *
 * Only one `intent-filter` that declares both `MAIN` and `LAUNCHER` makes a component
 * launchable. Two filters on the same component do not combine. The ordering of the
 * declarations is kept so the first launchable component wins.
 */
data class ManifestComponents(
    val packageName: String?,
    val components: List<Component>,
) {
    data class Component(
        /** Declared name, qualified with the manifest package. */
        val name: String,
        /** Class to instantiate: the alias target, or the activity itself. */
        val launchName: String,
        val enabled: Boolean,
        val launcher: Boolean,
        val order: Int,
    )

    /** Declared launcher components in document order, aliases included by their own name. */
    val launcherNames: Set<String>
        get() = components.filter { it.launcher }
            .mapTo(LinkedHashSet()) { it.name }

    /**
     * First enabled component whose own filter declares MAIN + LAUNCHER, as its launch
     * class (alias target for `activity-alias`).
     */
    fun launcherClass(enabled: ((String, Boolean) -> Boolean)? = null): String? =
        components.firstOrNull { it.launcher && isEnabled(it, enabled) }?.launchName

    /**
     * Historical fallback kept from the regex implementation: when no MAIN/LAUNCHER
     * filter exists, the first enabled component is launched anyway. This is a fallback,
     * not a launcher match; callers that need to know which rule fired should call
     * [launcherClass] first.
     */
    fun fallbackClass(enabled: ((String, Boolean) -> Boolean)? = null): String? =
        components.firstOrNull { isEnabled(it, enabled) }?.launchName

    fun entryClass(enabled: ((String, Boolean) -> Boolean)? = null): String? =
        launcherClass(enabled) ?: fallbackClass(enabled)

    private fun isEnabled(
        component: Component,
        enabled: ((String, Boolean) -> Boolean)?,
    ): Boolean = enabled?.invoke(component.name, component.enabled) ?: component.enabled
}

object ManifestParser {
    private const val ANDROID = "android:"
    private const val MAIN = "android.intent.action.MAIN"
    private const val LAUNCHER = "android.intent.category.LAUNCHER"

    fun parse(xml: String): ManifestComponents {
        val document = try {
            factory().newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        } catch (error: Exception) {
            throw IllegalArgumentException("无法解析 APK 清单", error)
        }
        val root = document.documentElement
            ?: throw IllegalArgumentException("APK 清单没有根元素")
        val packageName = root.getAttribute("package").takeIf { it.isNotBlank() }
        val application = childElements(root, "application").firstOrNull() ?: return ManifestComponents(packageName, emptyList())
        val components = mutableListOf<ManifestComponents.Component>()
        var order = 0
        val nodes = application.childNodes
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? Element ?: continue
            if (element.tagName != "activity" && element.tagName != "activity-alias") continue
            val declared = element.getAttribute("${ANDROID}name").takeIf { it.isNotBlank() } ?: continue
            val alias = element.tagName == "activity-alias"
            val target = if (alias) {
                element.getAttribute("${ANDROID}targetActivity").takeIf { it.isNotBlank() }
            } else {
                declared
            }
            if (target == null) continue
            components += ManifestComponents.Component(
                name = qualify(packageName, declared),
                launchName = qualify(packageName, target),
                enabled = element.getAttribute("${ANDROID}enabled") != "false",
                launcher = hasLauncherFilter(element),
                order = order++,
            )
        }
        return ManifestComponents(packageName, components)
    }

    /** MAIN and LAUNCHER must appear in the same `<intent-filter>` element. */
    private fun hasLauncherFilter(component: Element): Boolean =
        childElements(component, "intent-filter").any { filter ->
            val actions = childElements(filter, "action").map { it.getAttribute("${ANDROID}name") }
            val categories = childElements(filter, "category").map { it.getAttribute("${ANDROID}name") }
            MAIN in actions && LAUNCHER in categories
        }

    private fun childElements(parent: Element, name: String): List<Element> {
        val nodes = parent.childNodes
        val result = ArrayList<Element>()
        for (index in 0 until nodes.length) {
            val node = nodes.item(index)
            if (node is Element && node.tagName == name) result += node
        }
        return result
    }

    private fun qualify(packageName: String?, raw: String): String {
        if (packageName.isNullOrBlank()) return raw
        return when {
            raw.startsWith(".") -> packageName + raw
            raw.contains('.') -> raw
            else -> "$packageName.$raw"
        }
    }

    private fun factory(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        isExpandEntityReferences = false
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    }
}
