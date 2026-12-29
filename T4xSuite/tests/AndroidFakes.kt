// Canonical TEST-ONLY Android API fixtures, split by prepare_contract_sources.py.
// Each package section is a separate generated Kotlin compilation unit because
// Kotlin permits one package per file. Never compile this fixture into an APK.

package android.content

import android.content.pm.PackageManager
import android.net.Uri

data class Intent(val action: String = "", val data: Uri = Uri("")) {
    companion object { const val ACTION_VIEW = "view" }
}
class ActivityNotFoundException : RuntimeException()
interface SharedPreferences {
    fun getString(key: String, fallback: String?): String?
    fun getStringSet(key: String, fallback: Set<String>?): Set<String>?
    fun edit(): Editor
    interface Editor {
        fun putString(key: String, value: String): Editor
        fun putStringSet(key: String, value: Set<String>): Editor
        fun apply()
    }
}
abstract class Context {
    open val applicationContext: Context get() = this
    abstract val packageName: String
    abstract val packageManager: PackageManager
    abstract fun getSharedPreferences(name: String, mode: Int): SharedPreferences
    companion object { const val MODE_PRIVATE = 0 }
}

package android.content.pm

import android.content.Intent
import android.graphics.drawable.Drawable

class ApplicationInfo(val packageName: String, val flags: Int, val label: String, val launch: Boolean = true) {
    companion object { const val FLAG_SYSTEM = 1 }
}
open class PackageManager(val entries: List<ApplicationInfo>) {
    fun getInstalledApplications(flags: Int): List<ApplicationInfo> { check(flags == 0); return entries }
    fun getLaunchIntentForPackage(pkg: String): Intent? {
        if (pkg == "gone.app") error("Uninstalled during discovery")
        return if (entries.first { it.packageName == pkg }.launch) Intent() else null
    }
    fun getApplicationLabel(info: ApplicationInfo): CharSequence = info.label
    fun getApplicationIcon(info: ApplicationInfo): Drawable {
        if (info.packageName == "no.icon") error("Missing icon")
        return Drawable()
    }
}

package android.graphics

object Typeface { const val BOLD = 1; const val ITALIC = 2; const val MONOSPACE = 3 }

package android.graphics.drawable

class Drawable

package android.net

data class Uri(val value: String) {
    companion object { fun parse(value: String) = Uri(value) }
}

package android.text

object Spanned { const val SPAN_EXCLUSIVE_EXCLUSIVE = 33; const val SPAN_PRIORITY_SHIFT = 16 }
class TextPaint { var color = 0; var isUnderlineText = false }
data class SpanRecord(val span: Any, val start: Int, val end: Int, val flags: Int)
class SpannableStringBuilder : CharSequence {
    private val buffer = StringBuilder()
    val records = mutableListOf<SpanRecord>()
    override val length: Int get() = buffer.length
    override fun get(index: Int): Char = buffer[index]
    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = buffer.substring(startIndex, endIndex)
    override fun toString() = buffer.toString()
    fun append(value: String) { buffer.append(value) }
    fun append(value: Char) { buffer.append(value) }
    fun setSpan(span: Any, start: Int, end: Int, flags: Int) {
        check(start >= 0 && end > start && end <= length)
        records += SpanRecord(span, start, end, flags)
    }
    fun has(span: Any, text: String) = records.any {
        it.span == span && buffer.substring(it.start, it.end) == text && it.flags and 0xFF == 33
    }
}

package android.text.style

import android.text.TextPaint
import android.view.View

data class StyleSpan(val style: Int)
data class RelativeSizeSpan(val scale: Float)
data class ForegroundColorSpan(val color: Int)
data class BackgroundColorSpan(val color: Int)
data class TypefaceSpan(val typeface: Int)
class UnderlineSpan
abstract class ClickableSpan {
    abstract fun onClick(widget: View)
    open fun updateDrawState(ds: TextPaint) {}
}

package android.view

class View { val context = Unit }

package android.widget

class Toast {
    fun show() { shown++ }
    companion object {
        const val LENGTH_SHORT = 0
        var shown = 0
        fun makeText(context: Any, message: String, duration: Int) = Toast()
    }
}
