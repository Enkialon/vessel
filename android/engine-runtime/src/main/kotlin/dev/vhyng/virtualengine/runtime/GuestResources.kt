package dev.vhyng.virtualengine.runtime

import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Movie
import android.graphics.drawable.Drawable
import android.util.DisplayMetrics
import android.util.TypedValue
import java.io.InputStream

/**
 * Guest AssetManager copies framework-res without OEM overlays, so framework dimen lookups
 * like [android.R.dimen.status_bar_height] resolve to the AOSP base (e.g. 48dp → 168px) instead
 * of the device value (36dp → 126px). Delegate package 0x01 / 0x02 ids to [Resources.getSystem].
 */
class GuestResources(
    assets: AssetManager,
    metrics: DisplayMetrics,
    config: Configuration,
) : Resources(assets, metrics, config) {
    private val system: Resources = getSystem()

    override fun getDimension(id: Int): Float =
        if (isFrameworkId(id)) system.getDimension(id) else super.getDimension(id)

    override fun getDimensionPixelOffset(id: Int): Int =
        if (isFrameworkId(id)) system.getDimensionPixelOffset(id) else super.getDimensionPixelOffset(id)

    override fun getDimensionPixelSize(id: Int): Int =
        if (isFrameworkId(id)) system.getDimensionPixelSize(id) else super.getDimensionPixelSize(id)

    override fun getBoolean(id: Int): Boolean =
        if (isFrameworkId(id)) system.getBoolean(id) else super.getBoolean(id)

    override fun getInteger(id: Int): Int =
        if (isFrameworkId(id)) system.getInteger(id) else super.getInteger(id)

    override fun getString(id: Int): String =
        if (isFrameworkId(id)) system.getString(id) else super.getString(id)

    override fun getString(id: Int, vararg formatArgs: Any?): String =
        if (isFrameworkId(id)) system.getString(id, *formatArgs) else super.getString(id, *formatArgs)

    override fun getText(id: Int): CharSequence =
        if (isFrameworkId(id)) system.getText(id) else super.getText(id)

    override fun getText(id: Int, def: CharSequence?): CharSequence =
        if (isFrameworkId(id)) system.getText(id, def) else super.getText(id, def)

    override fun getQuantityText(id: Int, quantity: Int): CharSequence =
        if (isFrameworkId(id)) system.getQuantityText(id, quantity) else super.getQuantityText(id, quantity)

    override fun getQuantityString(id: Int, quantity: Int): String =
        if (isFrameworkId(id)) system.getQuantityString(id, quantity) else super.getQuantityString(id, quantity)

    override fun getQuantityString(id: Int, quantity: Int, vararg formatArgs: Any?): String =
        if (isFrameworkId(id)) {
            system.getQuantityString(id, quantity, *formatArgs)
        } else {
            super.getQuantityString(id, quantity, *formatArgs)
        }

    @Deprecated("Deprecated in Java")
    override fun getDrawable(id: Int): Drawable =
        if (isFrameworkId(id)) system.getDrawable(id) else super.getDrawable(id)

    override fun getDrawable(id: Int, theme: Theme?): Drawable =
        if (isFrameworkId(id)) system.getDrawable(id, theme) else super.getDrawable(id, theme)

    @Deprecated("Deprecated in Java")
    override fun getDrawableForDensity(id: Int, density: Int): Drawable? =
        if (isFrameworkId(id)) {
            system.getDrawableForDensity(id, density)
        } else {
            super.getDrawableForDensity(id, density)
        }

    override fun getDrawableForDensity(id: Int, density: Int, theme: Theme?): Drawable? =
        if (isFrameworkId(id)) {
            system.getDrawableForDensity(id, density, theme)
        } else {
            super.getDrawableForDensity(id, density, theme)
        }

    override fun getColor(id: Int, theme: Theme?): Int =
        if (isFrameworkId(id)) system.getColor(id, theme) else super.getColor(id, theme)

    @Deprecated("Deprecated in Java")
    override fun getColor(id: Int): Int =
        if (isFrameworkId(id)) system.getColor(id) else super.getColor(id)

    override fun getColorStateList(id: Int, theme: Theme?) =
        if (isFrameworkId(id)) system.getColorStateList(id, theme) else super.getColorStateList(id, theme)

    @Deprecated("Deprecated in Java")
    override fun getColorStateList(id: Int) =
        if (isFrameworkId(id)) system.getColorStateList(id) else super.getColorStateList(id)

    override fun getValue(id: Int, outValue: TypedValue, resolveRefs: Boolean) {
        if (isFrameworkId(id)) system.getValue(id, outValue, resolveRefs)
        else super.getValue(id, outValue, resolveRefs)
    }

    override fun getValueForDensity(id: Int, density: Int, outValue: TypedValue, resolveRefs: Boolean) {
        if (isFrameworkId(id)) system.getValueForDensity(id, density, outValue, resolveRefs)
        else super.getValueForDensity(id, density, outValue, resolveRefs)
    }

    override fun openRawResource(id: Int): InputStream =
        if (isFrameworkId(id)) system.openRawResource(id) else super.openRawResource(id)

    override fun openRawResource(id: Int, value: TypedValue): InputStream =
        if (isFrameworkId(id)) system.openRawResource(id, value) else super.openRawResource(id, value)

    @Deprecated("Deprecated in Java")
    override fun getMovie(id: Int): Movie =
        if (isFrameworkId(id)) system.getMovie(id) else super.getMovie(id)

    override fun getAnimation(id: Int) =
        if (isFrameworkId(id)) system.getAnimation(id) else super.getAnimation(id)

    override fun getLayout(id: Int) =
        if (isFrameworkId(id)) system.getLayout(id) else super.getLayout(id)

    override fun getXml(id: Int) =
        if (isFrameworkId(id)) system.getXml(id) else super.getXml(id)

    companion object {
        fun isFrameworkId(id: Int): Boolean {
            val pkg = (id ushr 24) and 0xff
            return pkg == 0x01 || pkg == 0x02
        }
    }
}
