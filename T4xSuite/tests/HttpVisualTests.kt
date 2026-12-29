package dev.t4xsuite.contracts.httpvisual

import dev.t4xsuite.proxy.HttpMessageEditor
fun runTests() {
    val expected = mapOf("GET" to "#76C182", "POST" to "#E0B170", "PUT" to "#5D83D4",
        "PATCH" to "#CE75A6", "DELETE" to "#CC5652", "HEAD" to "#C353D7",
        "OPTIONS" to "#C1B4E9", "CONNECT" to "#DBDBDB", "TRACE" to "#D9D9D9")
    expected.forEach { (method, hex) -> check(HttpMessageEditor.methodColorHex(method) == hex) }
    for (method in listOf("CUSTOM", "PROPFIND", "get", "", "PATCHX"))
        check(HttpMessageEditor.methodColorHex(method) == "#DADADA")
    for (status in -1..1000) check(HttpMessageEditor.statusColorHex(status) == when (status) {
        in 200..299 -> "#76C182"; in 400..599 -> "#CC5652"; else -> null
    })
    for (length in listOf(0, 1, 116, 117, 119, 120, 121, 500, 100000)) {
        val target = "x".repeat(length)
        val label = interceptTargetLabel(target)
        check(label == if (length <= 120) target else target.take(117) + "...")
        check(target.length == length && label.length <= 120)
    }
    val splitPair = "x".repeat(116) + "\uD83D\uDE00" + "y".repeat(100)
    check(interceptTargetLabel(splitPair) == "x".repeat(116) + "...")
    val fullPair = "x".repeat(115) + "\uD83D\uDE00" + "y".repeat(100)
    check(interceptTargetLabel(fullPair) == fullPair.take(117) + "...")
    println("PASS HTTP presentation: method/status palette and bounded Unicode-safe display labels")
}

// @production HttpVisualTests_1
