package dev.t4xsuite.contracts.aiattachment

import dev.t4xsuite.ai.AiContextBuilder
class State(val activeContext: String)
fun compose(text: String, attached: String): String {
    val state = State(attached)
    var prompt = text

// @production AiAttachmentTests_1

    return prompt
}
fun runTests() {
    var checks = 0
    for (kind in listOf("repeater", "history", "proxy")) {
        val tag = "@$kind"
        check(compose("Explain this request", tag) == "$tag Explain this request"); checks++
        check(compose("$tag Explain", tag) == "$tag Explain"); checks++
        check(compose("${tag.uppercase()} Explain", tag) == "${tag.uppercase()} Explain"); checks++
        val parsed = AiContextBuilder.parseMentions(compose("Explain", tag))
        check(parsed.single().kind == kind && parsed.single().rawToken == tag); checks++
    }
    for (tag in listOf("@repeater#2", "@history#42")) {
        val attached = tag.substringBefore('#')
        check(compose("$tag Explain", attached) == "$tag Explain"); checks++
    }
    check(compose("Explain", "") == "Explain"); checks++
    check(compose("@history Explain", "@repeater") == "@repeater @history Explain"); checks++
    println("PASS attached context: $checks mention composition checks")
}
