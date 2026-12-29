package dev.t4xsuite.contracts.airendering

import android.graphics.Typeface
import android.text.*
import android.text.style.*
import dev.t4xsuite.ai.AiContextBuilder
typealias TypefaceSpanCompat = TypefaceSpan
class Renderer {
    fun markdown(text: String) = markdownText(text)
    fun user(content: String) = userBubbleDisplay(content)

// @production AiRenderingTests_1

// @production AiRenderingTests_2

}
fun runTests() {
    val renderer = Renderer()
    var markdownChecks = 0
    var contextChecks = 0
    fun md(value: Boolean) { check(value) { "Markdown check ${markdownChecks + 1}" }; markdownChecks++ }
    fun ctx(value: Boolean) { check(value) { "Context check ${contextChecks + 1}" }; contextChecks++ }
    for (marker in listOf("#", "##", "###")) {
        val heading = renderer.markdown("$marker Heading")
        md(heading.toString() == "Heading")
        md(heading.has(StyleSpan(Typeface.BOLD), "Heading"))
        md(heading.has(RelativeSizeSpan(1.16f), "Heading"))
    }
    val mixed = renderer.markdown("Use **bold**, *italic*, and `token` here.")
    md(mixed.toString() == "Use bold, italic, and token here.")
    md(mixed.has(StyleSpan(Typeface.BOLD), "bold"))
    md(mixed.has(StyleSpan(Typeface.ITALIC), "italic"))
    md(mixed.has(TypefaceSpan(Typeface.MONOSPACE), "token"))
    md(mixed.has(ForegroundColorSpan(0xFFD6B56D.toInt()), "token"))
    md(mixed.has(BackgroundColorSpan(0xFF1A222D.toInt()), "token"))
    md('\n' !in mixed.toString())
    val bullets = renderer.markdown("- **First**\n* Second `item`\n\nTail")
    md(bullets.toString() == "• First\n• Second item\n\nTail")
    md(bullets.has(StyleSpan(Typeface.BOLD), "First"))
    md(bullets.has(TypefaceSpan(Typeface.MONOSPACE), "item"))
    val opaque = renderer.markdown("Read `**raw** *literal* # -` now")
    md(opaque.toString() == "Read **raw** *literal* # - now")
    md(opaque.records.none { it.span is StyleSpan })
    val unmatched = "Keep **open and `unfinished"
    md(renderer.markdown(unmatched).toString() == unmatched)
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
    val headingCode = renderer.markdown("## Use `token`")
    md(headingCode.toString() == "Use token")
    md(headingCode.has(RelativeSizeSpan(1.16f), "Use token"))
    md(headingCode.has(ForegroundColorSpan(0xFFD6B56D.toInt()), "token"))
    val separator = "\n\n[Selected T4xSuite context]\n"
    for (kind in listOf("repeater", "history", "proxy")) {
        val prompt = "@$kind Explain **literally** `this`\nKeep this line"
        val raw = prompt + separator + "GET / HTTP/1.1\nAuthorization: raw\n{\"secret\":42,\"mention\":\"@history\"}"
        val before = raw
        val display = renderer.user(raw)
        ctx(display.first == prompt)
        ctx(display.second == listOf("@$kind"))
        ctx(raw == before && raw.contains("Authorization: raw"))
    }
    val numbered = renderer.user("@HISTORY#42 @repeater#8 @history#42 Explain" + separator + "@proxy")
    ctx(numbered.first == "@HISTORY#42 @repeater#8 @history#42 Explain")
    ctx(numbered.second == listOf("@history#42", "@repeater#8"))
    ctx(renderer.user("Just a prompt") == ("Just a prompt" to emptyList<String>()))
    ctx(renderer.user("@proxy Explain") == ("@proxy Explain" to listOf("@proxy")))
    ctx(renderer.user("Explain" + separator + "@proxy").first == "Explain")
    ctx(renderer.user("Explain" + separator + "@proxy").second == listOf("Context attached"))
    ctx(renderer.user("Mention [Selected T4xSuite context] literally").first == "Mention [Selected T4xSuite context] literally")
    ctx(renderer.user("Prompt\n[Selected T4xSuite context]\nmanual").first == "Prompt\n[Selected T4xSuite context]\nmanual")
    ctx(renderer.user(separator + "payload").first == "")
    ctx(renderer.user(separator + "payload").second == listOf("Context attached"))
    println("PASS AI rendering: $markdownChecks Markdown + $contextChecks context checks")
}
