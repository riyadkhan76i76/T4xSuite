package dev.t4xsuite.contracts.browsersource

// @production BrowserSourceTests_1

fun runTests() {
    check(BrowserSource.matches("aAaA", "Aa").contentEquals(intArrayOf(0, 1, 2)))
    check(BrowserSource.matches("İıΣσς", "σ").contentEquals(intArrayOf(2, 3, 4)))
    check(BrowserSource.matches("abc", "").isEmpty())
    check(BrowserSource.matches("a".repeat(524_000), "a".repeat(4095) + "b").isEmpty())
    val html = "<html><body><br><div title='a>b'>text</div><!-- <x> --><script>if(a<b){x='</fake>'}</script></body></html>"
    val pretty = BrowserSource.pretty(html)
    check(pretty.replace("\n", "").replace("  ", "") == html)
    check("if(a<b){x='</fake>'}" in pretty)
    check("title='a>b'" in pretty)
    check(BrowserSource.pretty("<x>".repeat(174_000)).length <= BrowserSource.MAX_JSON)
    val inks = BrowserSource.syntax("<div a='x'><!-- comment --></div>" + "x".repeat(140_000) + "<hidden>")
    check(inks.any { it.color == 0xFF76C182.toInt() })
    check(inks.any { it.color == 0xFF8E9BAE.toInt() })
    check(inks.all { it.start >= 0 && it.end <= BrowserSource.MAX_SYNTAX && it.end > it.start })
    check(BrowserSource.syntax("<x a='b'>".repeat(20_000)).size <= 4096)
    val (draft, scheme) = BrowserSource.repeaterDraft("https://example.test:8443/a%2Fb?q=%0D%0A#secret")
    check(scheme == "https")
    check(draft == "GET https://example.test:8443/a%2Fb?q=%0D%0A HTTP/1.1\r\nHost: example.test:8443\r\n\r\n")
    check(BrowserSource.repeaterDraft("http://[::1]:8080/#frag").first.contains("Host: [::1]:8080\r\n"))
    for (bad in listOf("javascript:alert(1)", "file:///tmp/a", "about:blank", "https://u:p@example.test/",
        "https://example.test:0/", "https://example.test:65536/", "https://example.test/\r\nX: y", "https:///a")) {
        check(runCatching { BrowserSource.repeaterDraft(bad) }.isFailure) { bad }
    }
    check(BrowserSource.parseCookieHeader(null).isEmpty())
    check(BrowserSource.parseCookieHeader("a=1; token=abc==; a=2; empty=; invalid").map { it.name to it.value } ==
        listOf("a" to "1", "token" to "abc==", "a" to "2", "empty" to ""))
    val cookie = BrowserSource.CookieWrite("session", "abc==", sameSite = "None", httpOnly = true)
    check(BrowserSource.setCookieHeader("https://example.test/", cookie) ==
        "session=abc==; Path=/; SameSite=None; Secure; HttpOnly")
    check(BrowserSource.setCookieHeader("http://example.test/", cookie.copy(sameSite = "Lax")) ==
        "session=abc==; Path=/; SameSite=Lax; HttpOnly")
    for (bad in listOf(cookie, cookie.copy(sameSite = "Default", secure = true))) {
        check(runCatching { BrowserSource.setCookieHeader("http://example.test/", bad) }.isFailure)
    }
    for (control in listOf('\r', '\n', '\u0000', '\u0001', '\u007f', '\u0085')) {
        for (bad in listOf(cookie.copy(name = "a${control}b"), cookie.copy(value = "a${control}b"),
            cookie.copy(domain = "example.test$control"), cookie.copy(path = "/$control"),
            cookie.copy(maxAge = "1$control"), cookie.copy(sameSite = "Lax$control"))) {
            check(runCatching { BrowserSource.setCookieHeader("https://example.test/", bad) }.isFailure)
        }
        check(runCatching { BrowserSource.cookieUrl("https://example.test/$control") }.isFailure)
    }
    for (bad in listOf(cookie.copy(name = "x;y"), cookie.copy(value = "x; Secure"),
        cookie.copy(domain = "evil.test"), cookie.copy(path = "/; Secure"), cookie.copy(maxAge = "1.5"))) {
        check(runCatching { BrowserSource.setCookieHeader("https://example.test/", bad) }.isFailure)
    }
    for (bad in listOf("https://u:p@example.test/", "javascript:alert(1)", "https://example.test:0/")) {
        check(runCatching { BrowserSource.cookieUrl(bad) }.isFailure)
    }
    val deletions = BrowserSource.deleteCookieHeaders("https://example.test/", "session", "/account")
    check(deletions.size == 2 && deletions.all { "; Max-Age=0" in it && "; Expires=Thu, 01 Jan 1970 00:00:00 GMT" in it })
    check(deletions[0].contains("Path=/account") && deletions[1].contains("Domain=.example.test"))
    check(BrowserSource.deleteCookieHeaders("https://[::1]/", "session").size == 1)
    check(BrowserSource.deleteCookieHeaders("https://example.test/", "__Host-session").single().contains("; Secure"))
    check(BrowserSource.setCookieHeader("https://sub.example.test/", cookie.copy(domain = ".example.test", maxAge = "3600"))
        .contains("; Domain=.example.test; Path=/; Max-Age=3600"))
    val hostOnly = cookie.copy(name = "__Host-sid", sameSite = "Strict", secure = true)
    check(BrowserSource.setCookieHeader("https://example.test/", hostOnly) ==
        "__Host-sid=abc==; Path=/; SameSite=Strict; Secure; HttpOnly")
    check(runCatching { BrowserSource.setCookieHeader("https://example.test/", hostOnly.copy(domain = ".example.test")) }.isFailure)
    check(BrowserSource.parseCookieHeader(" \u0000; a=1").single().let { it.name == "a" && it.value == "1" })
    println("PASS Browser Source bounds, formatting, search, syntax, URL drafts and cookie validation")
}
