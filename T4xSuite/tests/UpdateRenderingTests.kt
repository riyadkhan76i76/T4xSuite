package dev.t4xsuite.contracts.updaterendering

import android.content.*
import android.graphics.Typeface
import android.net.Uri
import android.text.*
import android.text.style.*
import android.view.View
import android.widget.Toast
class Renderer {
    val launches = mutableListOf<Intent>()
    var browserAvailable = true
    fun startActivity(intent: Intent) {
        if (!browserAvailable) throw ActivityNotFoundException()
        launches += intent
    }
    fun markdown(text: String) = renderMarkdownSpannable(text) as SpannableStringBuilder
    fun newer(remote: String, current: String = "1.4.0") = isNewerVersion(remote, current)

// @production UpdateRenderingTests_1

// @production UpdateRenderingTests_2

}
fun runTests() {
    val renderer = Renderer()
    var markdownChecks = 0
    var versionChecks = 0
    fun md(value: Boolean) { check(value) { "Update Markdown check ${markdownChecks + 1}" }; markdownChecks++ }
    fun version(value: Boolean) { check(value); versionChecks++ }
    for ((marker, scale) in listOf("#" to 1.22f, "##" to 1.14f, "###" to 1.07f)) {
        val heading = renderer.markdown("$marker Heading")
        md(heading.toString() == "Heading")
        md(heading.has(StyleSpan(Typeface.BOLD), "Heading"))
        md(heading.has(RelativeSizeSpan(scale), "Heading"))
        md(heading.has(ForegroundColorSpan(0xFFF2F4F7.toInt()), "Heading"))
    }
    val mixed = renderer.markdown("Use **bold**, *italic*, _also italic_, and `token` here.")
    md(mixed.toString() == "Use bold, italic, also italic, and token here.")
    md(mixed.has(StyleSpan(Typeface.BOLD), "bold"))
    md(mixed.has(StyleSpan(Typeface.ITALIC), "italic"))
    md(mixed.has(StyleSpan(Typeface.ITALIC), "also italic"))
    md(mixed.has(TypefaceSpan(Typeface.MONOSPACE), "token"))
    md(mixed.has(ForegroundColorSpan(0xFFD6B56D.toInt()), "token"))
    md(mixed.has(BackgroundColorSpan(0xFF1A222D.toInt()), "token"))
    md('\n' !in mixed.toString())
    val bullets = renderer.markdown("- **First**\n* Second `item`\n\nTail")
    md(bullets.toString() == "• First\n• Second item\n\nTail")
    md(bullets.has(ForegroundColorSpan(0xFFC5D0DC.toInt()), "• "))
    md(bullets.has(StyleSpan(Typeface.BOLD), "First"))
    md(bullets.has(TypefaceSpan(Typeface.MONOSPACE), "item"))
    val opaque = renderer.markdown("Read `**raw** *literal* _name_ # -` now")
    md(opaque.toString() == "Read **raw** *literal* _name_ # - now")
    md(opaque.records.none { it.span is StyleSpan })
    val fenced = renderer.markdown("Before\n```kotlin\n# literal **bold** `tick`\n\n  val x = 1\n```\nAfter")
    md(fenced.toString() == "Before\n# literal **bold** `tick`\n\n  val x = 1\nAfter")
    md(fenced.has(TypefaceSpan(Typeface.MONOSPACE), "# literal **bold** `tick`"))
    md(fenced.has(ForegroundColorSpan(0xFFC5D0DC.toInt()), "  val x = 1"))
    md(fenced.records.none { it.span is StyleSpan || it.span is BackgroundColorSpan })
    md(renderer.markdown("```\n- raw\n```").toString() == "- raw")
    md(renderer.markdown("```\n**unclosed fence").has(TypefaceSpan(Typeface.MONOSPACE), "**unclosed fence"))
    md(renderer.markdown("Keep **open and `unfinished").toString() == "Keep **open and `unfinished")
    md(renderer.markdown("#### Literal\nnot # heading").toString() == "#### Literal\nnot # heading")
    val nested = renderer.markdown("**bold *italic* text**")
    md(nested.toString() == "bold italic text")
    md(nested.has(StyleSpan(Typeface.BOLD), "bold italic text"))
    md(nested.has(StyleSpan(Typeface.ITALIC), "italic"))
    val unicode = renderer.markdown("😀 `α` and `β`.")
    md(unicode.toString() == "😀 α and β.")
    md(unicode.has(TypefaceSpan(Typeface.MONOSPACE), "α"))
    md(unicode.has(TypefaceSpan(Typeface.MONOSPACE), "β"))
    md(renderer.markdown("\n\n").toString() == "\n\n")
    md(renderer.markdown("").toString() == "")
    md(renderer.markdown("# \n- \n```\n\n```").toString() == "\n• \n")
    md(renderer.markdown("## Windows\r\n- line").toString() == "Windows\n• line")
    val headingCode = renderer.markdown("## Use `token`")
    md(headingCode.toString() == "Use token")
    md(headingCode.has(RelativeSizeSpan(1.14f), "Use token"))
    md(headingCode.has(ForegroundColorSpan(0xFFD6B56D.toInt()), "token"))
    md(headingCode.records.single { it.span == ForegroundColorSpan(0xFFF2F4F7.toInt()) }.flags shr 16 == 1)
    val longNotes = "- release detail\n".repeat(200)
    md(renderer.markdown(longNotes).toString() == "• release detail\n".repeat(200))
    val links = renderer.markdown("Visit [Release](https://example.org/v1?q=a&b=2#notes) or [HTTP](http://example.org/).")
    md(links.toString() == "Visit Release or HTTP.")
    md(links.has(ForegroundColorSpan(0xFFD6B56D.toInt()), "Release"))
    md(links.has(ForegroundColorSpan(0xFFD6B56D.toInt()), "HTTP"))
    md(links.records.filter { it.span is UnderlineSpan }.map { links.subSequence(it.start, it.end).toString() } == listOf("Release", "HTTP"))
    val clicks = links.records.filter { it.span is ClickableSpan }
    md(clicks.map { links.subSequence(it.start, it.end).toString() } == listOf("Release", "HTTP"))
    md(renderer.launches.isEmpty())
    clicks.forEach { (it.span as ClickableSpan).onClick(View()) }
    md(renderer.launches.map { it.action } == listOf(Intent.ACTION_VIEW, Intent.ACTION_VIEW))
    md(renderer.launches.map { it.data.value } == listOf("https://example.org/v1?q=a&b=2#notes", "http://example.org/"))
    val paint = TextPaint()
    (clicks.first().span as ClickableSpan).updateDrawState(paint)
    md(paint.color == 0xFFD6B56D.toInt() && paint.isUnderlineText)
    renderer.browserAvailable = false
    (clicks.first().span as ClickableSpan).onClick(View())
    md(Toast.shown == 1 && renderer.launches.size == 2)
    for (url in listOf("javascript:alert(1)", "file:///x", "content://x", "intent://x", "data:text/plain,x", "ftp://x", "HTTPS://x")) {
        val rejected = renderer.markdown("[**literal**]($url)")
        md(rejected.toString() == "[**literal**]($url)" && rejected.records.isEmpty())
    }
    val codeLink = renderer.markdown("`[code](https://example.org)`\n```\n[fence](http://example.org)\n```")
    md(codeLink.toString() == "[code](https://example.org)\n[fence](http://example.org)")
    md(codeLink.records.none { it.span is ClickableSpan || it.span is UnderlineSpan })
    val headingLink = renderer.markdown("## [Release](https://example.org)")
    md(headingLink.toString() == "Release" && headingLink.records.any { it.span is ClickableSpan })
    md(renderer.markdown("[unfinished](https://example.org").toString() == "[unfinished](https://example.org")
    version(!renderer.newer(" v1.4.0 "))
    version(renderer.newer("V1.4.1"))
    version(!renderer.newer("v1.0.0"))
    version(!renderer.newer("v1.4.0"))
    version(!renderer.newer("v0.8.9"))
    version(!renderer.newer(""))
    version(!renderer.newer("v1.4.0-beta"))
    version(renderer.newer("v1.4.0.1"))
    println("PASS update rendering: $markdownChecks Markdown + $versionChecks version checks")
}
