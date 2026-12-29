package dev.t4xsuite.tests

import dev.t4xsuite.core.HarException
import dev.t4xsuite.core.HarReader
import dev.t4xsuite.core.ImportProblem
import dev.t4xsuite.core.Rule
import dev.t4xsuite.core.markdown
import java.io.File
import java.io.FilterInputStream
import java.io.InterruptedIOException

private fun parse(json: String) = HarReader.read(json.byteInputStream())
private fun wrap(vararg entries: String) = """{"log":{"entries":[${entries.joinToString()}]}}"""
private fun entry(
    headers: String,
    url: String = "https://user:pass@sample.test:8443/private?query-secret=value#fragment-secret",
    method: String = "GET",
    status: Int = 200,
) = """{
    "request": {"url":"$url", "method":"$method", "headers":[
        {"name":"Authorization", "value":"Bearer auth-secret"},
        {"name":"X-Sensitive", "value":"custom-secret"}
    ], "postData":{"text":"request-secret"}},
    "time":2.75,
    "response":{"status":$status,"content":{"text":"body-secret","mimeType":"text/html"},"headers":[$headers]}
}"""

fun runCoreTests() {
    var passed = 0
    fun test(label: String, block: () -> Unit) {
        block()
        passed++
        println("PASS $label")
    }

    test("bundled demo and grouping") {
        val demo = HarReader.read(File("assets/demo.har").inputStream())
        check(demo.exchanges.size == 4)
        check(demo.findings.size == 6 && demo.findings.all { it.count == 1 })
        check(demo.exchanges[2].searchable.contains("post"))
        check(demo.exchanges[3].searchable.contains("401"))
    }
    test("secrets discarded; duplicate headers intact; report has no endpoint") {
        val capture = parse(wrap(entry("""
            {"name":"Set-Cookie","value":"session=cookie-secret"},
            {"name":"Set-Cookie","value":"prefs=other-secret; Secure; HttpOnly; SameSite=Strict"},
            {"name":"Content-Type","value":"TEXT/HTML; boundary=param-secret"},
            {"name":"Content-Security-Policy","value":"script-src 'nonce-nonce-secret'"}
        """)))
        val row = capture.exchanges.single()
        check(row.host == "sample.test:8443" && row.path == "/private" && row.elapsedMs == 2L)
        check(row.requestHeaders.all { it.summary == null })
        check(row.responseHeaders.count { it.name == "set-cookie" && it.summary == null } == 2)
        check(row.responseHeaders[2].summary == "text/html")
        val report = markdown(capture)
        for (secret in listOf("user:pass", "auth-secret", "custom-secret", "request-secret", "body-secret", "cookie-secret", "other-secret", "param-secret", "nonce-secret", "query-secret", "fragment-secret")) {
            check(secret !in capture.toString() && secret !in row.searchable && secret !in report)
        }
        check("/private" !in report && "sample.test" !in report)
        check(capture.findings.none { it.rule == Rule.CSP })
    }
    test("headers and cookies with protective attributes") {
        val protected = parse(wrap(entry("""
            {"name":"Content-Type", "value":"text/html"},
            {"name":"Content-Security-Policy", "value":"default-src 'none'; frame-ancestors 'none'"},
            {"name":"Strict-Transport-Security", "value":"MAX-AGE = 31536000; includeSubDomains"},
            {"name":"Set-Cookie", "value":"sid=demo; Secure; HttpOnly; samesite=Lax"}
        """)))
        check(protected.findings.isEmpty())
    }
    test("report-only policy, disabled HSTS, and cookie attribute parsing") {
        val headers = """
            {"name":"Content-Security-Policy-Report-Only", "value":"frame-ancestors 'none'"},
            {"name":"Strict-Transport-Security", "value":"max-age=0"},
            {"name":"Set-Cookie", "value":"sid=demo; NotSecure; NotHttpOnly; SameSite=unknown"}
        """
        val capture = parse(wrap(entry(headers), entry(headers)))
        check(capture.findings.map { it.rule } == Rule.entries && capture.findings.all { it.count == 2 })
    }
    test("response context and missing status") {
        check(parse(wrap(entry("", method = "HEAD"), entry("", status = 0), entry("", status = 204),
            entry("""{"name":"Content-Type","value":"application/json"}"""))).findings.isEmpty())
        val http = parse(wrap(entry("", url = "http://sample.test/")))
        check(http.findings.map { it.rule } == listOf(Rule.CSP, Rule.FRAME))
    }
    test("strict object structure and empty captures") {
        check(parse(wrap()).exchanges.isEmpty())
        for (bad in listOf("[]", "{}", "{unquoted:1}", "${wrap()} false", "${wrap()} /* comment */", """{"log":{"entries":[],"entries":[]}}""", wrap(entry("", url = "file:///private")))) {
            check(runCatching { parse(bad) }.isFailure)
        }
    }
    test("byte, entry, headers and depth limits") {
        fun problem(json: String) = (runCatching { parse(json) }.exceptionOrNull() as? HarException)?.problem
        check(problem(wrap() + " ".repeat(8 * 1024 * 1024)) == ImportProblem.TOO_LARGE)
        check(problem(wrap(*Array(2501) { entry("") })) == ImportProblem.TOO_MANY)
        val many = List(97) { """{"name":"X-Test","value":"v"}""" }.joinToString()
        check(problem(wrap(entry(many))) == ImportProblem.TOO_MANY)
        val flooded = List(96) { """{"name":"X-Test","value":"v"}""" }.joinToString()
        check(problem(wrap(*Array(250) { entry(flooded) })) == ImportProblem.TOO_MANY)
        val nested = "[".repeat(50) + "0" + "]".repeat(50)
        check(runCatching { parse("""{"ignored":$nested,"log":{"entries":[]}}""") }.isFailure)
    }
    test("interruption closes source") {
        var closed = false
        val source = object : FilterInputStream(wrap().byteInputStream()) {
            override fun close() { closed = true; super.close() }
        }
        try {
            Thread.currentThread().interrupt()
            check(runCatching { HarReader.read(source) }.exceptionOrNull() is InterruptedIOException)
        } finally {
            Thread.interrupted()
        }
        check(closed)
    }
    println("$passed core tests passed.")
}
