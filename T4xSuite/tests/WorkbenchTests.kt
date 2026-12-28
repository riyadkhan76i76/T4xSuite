package dev.t4xsuite.contracts.workbench

import dev.t4xsuite.proxy.HttpMessageEditor as Editor
import dev.t4xsuite.proxy.WorkbenchTools as Tools
import dev.t4xsuite.proxy.RepeaterClient as Client
import dev.t4xsuite.proxy.ProxyExchange
import java.net.ServerSocket
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.io.ByteArrayOutputStream
import java.io.File

/** JDK 17 has no non-deprecated thread-id accessor for the allocation bean. */
@Suppress("DEPRECATION")
private fun currentThreadId(): Long = Thread.currentThread().id

fun runTests(args: Array<String>) {
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS Workbench: $name") }
    test("64 KiB demand pages progress through 16 MiB under a 256 Ki UTF-16 sliding window") {
        var reads = 0
        val source = object : Tools.ChunkSource {
            override val length = 16 * 1024 * 1024
            override fun readChunk(offset: Int, maxBytes: Int): ByteArray {
                check(maxBytes <= 65536); reads++
                return ByteArray(minOf(maxBytes, length - offset)) { (offset / 65536 % 26 + 65).toByte() }
            }
        }
        val window = Tools.RenderWindow()
        check(reads == 0)
        while (window.end < source.length) {
            val before = reads
            val rendered = window.append(Tools.page(source, window.end))
            check(reads == before + 1 && rendered.length <= 262144 && rendered.length == window.chars)
            check(window.start == maxOf(0, window.end - 262144))
        }
        check(reads == 256 && window.end == source.length && window.start > 0)
        check(Tools.rangeNotice(window.start, window.end, source.length) == "Bytes ${window.start}–${window.end} / ${source.length}")
        val hexWindow = Tools.RenderWindow()
        repeat(8) {
            val rendered = hexWindow.append(Tools.page(source, hexWindow.end, hex = true))
            check(rendered.length <= Tools.WINDOW_CHARS)
        }
        check(hexWindow.start > 0 && hexWindow.end == 8 * 65536)
    }
    test("UTF-8 chunk boundaries preserve emoji and missing sources fail safely") {
        val original = "x".repeat(65535) + "😀世界tail"
        val source = Tools.TextSource(original)
        val first = Tools.page(source, 0, utf8 = true)
        val second = Tools.page(source, first.end, utf8 = true)
        check(first.end == 65535 && first.text + second.text == original)
        check(Tools.PrefixSource("head\n\n", source).readChunk(0, 1000000).size == 65536)
        val missing = object : Tools.ChunkSource {
            override val length = 1
            override fun readChunk(offset: Int, maxBytes: Int) = byteArrayOf()
        }
        check(runCatching { Tools.page(missing, 0) }.isFailure)
    }
    fun reject(block: () -> Unit) { check(runCatching(block).isFailure) { "Unsafe/invalid input accepted" } }
    fun token(claims: String, header: String = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}"): String {
        fun part(s: String) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
        return part(header) + "." + part(claims) + ".signature"
    }
    val request = "POST http://example.test/a?x=[1-2] HTTP/1.1\r\nHost: example.test\r\nX-Test: a'\"${'$'}`\\b\r\nContent-Length: 1\r\n\r\n@literal'\"${'$'}`\\\r\néÿ"
    test("exports preserve quotes, CRLF, non-ASCII bytes and literal at-sign") {
        val curl = Editor.copyAsCurl(request, "http")
        val python = Editor.copyAsPython(request, "http")
        check("--data-raw" in curl && "--globoff --path-as-is" in curl && "--insecure" !in curl)
        check("allow_redirects=False" in python && "verify=False" !in python && "data=b'" in python)
        File(args[0], "export.sh").writeText(curl)
        File(args[0], "export.py").writeText(python)
        File(args[0], "body.bin").writeBytes(request.substringAfter("\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
    }
    test("exports validate framing, Host and unsupported bytes without execution") {
        for (raw in listOf("GET / HTTP/1.1\r\n\r\n", request.replace("example.test\r\n", "other.test\r\n"), request + "\u0000")) {
            reject { Editor.copyAsCurl(raw) }; reject { Editor.copyAsPython(raw) }
        }
        check("https://example.test/" in Editor.copyAsCurl("GET / HTTP/1.1\nHost: example.test"))
    }
    val unicode = "<&\"' héllo 世界 😀\n\\"
    for (codec in Tools.Codec.entries) test("${codec.label} UTF-8 encode/decode round trip") {
        check(Tools.convert(Tools.convert(unicode, codec, true), codec, false) == unicode)
        check(Tools.convert(Tools.convert("", codec, true), codec, false).isEmpty())
    }
    test("malformed encodings and invalid UTF-8 fail closed") {
        for ((codec, value) in listOf(Tools.Codec.BASE64 to "!", Tools.Codec.BASE64 to "/w==", Tools.Codec.URL to "%xy",
            Tools.Codec.HEX to "a", Tools.Codec.HEX to "ff", Tools.Codec.UNICODE to "\\uD800", Tools.Codec.UNICODE to "\\u0",
            Tools.Codec.HTML to "&#xD800;", Tools.Codec.HTML to "&#1114112;", Tools.Codec.GZIP to "bm90IGd6aXA=")) {
            reject { Tools.convert(value, codec, false) }
        }
        check(Tools.convert("&#x1f600;&amp;&lt;&#39;", Tools.Codec.HTML, false) == "😀&<'")
    }
    test("tool text/output and gzip expansion limits") {
        reject { Tools.convert("x".repeat(Tools.MAX_TEXT + 1), Tools.Codec.BASE64, true) }
        reject { Tools.convert("x".repeat(Tools.MAX_TEXT), Tools.Codec.UNICODE, true) }
        val bytes = ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(bytes).use { it.write(ByteArray(Tools.MAX_TEXT + 1) { 65 }) }
        reject { Tools.convert(java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()), Tools.Codec.GZIP, false) }
    }
    test("JWT pretty header/payload, expiry boundary and unverified label") {
        val jwt = Tools.inspectJwt(token("{\"exp\":101,\"role\":\"user\"}"), 100)
        check("\n" in jwt.payload && "HS256" in jwt.header && jwt.expiration.startsWith("Not expired"))
        check("NOT verified" in jwt.expiration)
        check(Tools.inspectJwt(token("{\"exp\":100}"), 100).expiration.startsWith("Expired"))
        check(Tools.inspectJwt(token("{}"), 100).expiration.startsWith("No exp"))
    }
    test("JWT unsigned/tampered output never preserves a signature") {
        val original = token("{\"role\":\"user\"}")
        for (preserve in listOf(true, false)) {
            val changed = Tools.tamperJwt(original, "{\"role\":\"admin\",\"exp\":0}", preserve)
            check(changed.endsWith('.') && !changed.endsWith("signature"))
            val inspected = Tools.inspectJwt(changed, 100)
            check("admin" in inspected.payload && (if (preserve) "HS256" else "none") in inspected.header)
        }
    }
    test("JWT rejects malformed tokens, nonnumeric exp, deep JSON and trailing data") {
        for (claims in listOf("[]", "{}{}", "{\"exp\":\"1\"}", "{\"exp\":null}", "{\"exp\":true}",
            "{\"a\":" + "[".repeat(33) + "0" + "]".repeat(33) + "}")) reject { Tools.inspectJwt(token(claims)) }
        reject { Tools.inspectJwt("eyJ.invalid") }
        reject { Tools.tamperJwt(token("{}"), "{bad}", false) }
    }
    test("diff additions/removals/changes preserve both sides") {
        for ((a, b) in listOf("same\r\nold\nend" to "same\nnew\nend", "" to "one\ntwo", "a\na\nb" to "a\nb\nb")) {
            val lines = Tools.diff(a, b)
            check(lines.mapNotNull { it.left }.joinToString("\n") == a.replace("\r\n", "\n"))
            check(lines.mapNotNull { it.right }.joinToString("\n") == b.replace("\r\n", "\n"))
            check(lines.any { it.kind == '+' } && lines.any { it.kind == '-' })
        }
        check(Tools.diff("same", "same").single().kind == ' ')
    }
    fun checkDiff(a: String, b: String, equalCount: Int): List<Tools.DiffLine> {
        val lines = Tools.diff(a, b)
        check(lines.mapNotNull { it.left } == a.replace("\r\n", "\n").split('\n'))
        check(lines.mapNotNull { it.right } == b.replace("\r\n", "\n").split('\n'))
        check(lines.count { it.kind == ' ' } == equalCount) { "Nonminimal diff: $lines" }
        check(lines.all { when (it.kind) {
            ' ' -> it.left != null && it.left == it.right
            '-' -> it.left != null && it.right == null
            '+' -> it.left == null && it.right != null
            else -> false
        } })
        return lines
    }
    // The previous quadratic algorithm is a small-input oracle only; never used by stress tests.
    fun referenceDiff(a: String, b: String): List<Tools.DiffLine> {
        val left = a.replace("\r\n", "\n").split('\n'); val right = b.replace("\r\n", "\n").split('\n')
        check(left.size <= 16 && right.size <= 16)
        val width = right.size + 1; val grid = ShortArray((left.size + 1) * width)
        for (i in left.indices.reversed()) for (j in right.indices.reversed()) {
            grid[i * width + j] = (if (left[i] == right[j]) 1 + grid[(i + 1) * width + j + 1]
                else maxOf(grid[(i + 1) * width + j], grid[i * width + j + 1]).toInt()).toShort()
        }
        val lines = mutableListOf<Tools.DiffLine>(); var i = 0; var j = 0
        while (i < left.size || j < right.size) when {
            i < left.size && j < right.size && left[i] == right[j] -> lines.add(Tools.DiffLine(' ', left[i++], right[j++]))
            i < left.size && (j == right.size || grid[(i + 1) * width + j] >= grid[i * width + j + 1]) -> lines.add(Tools.DiffLine('-', left[i++], null))
            else -> lines.add(Tools.DiffLine('+', null, right[j++]))
        }
        return lines
    }
    test("diff empty slots preserve the existing single empty line and trailing blanks") {
        check(checkDiff("", "", 1) == listOf(Tools.DiffLine(' ', "", "")))
        check(checkDiff("", "one\ntwo", 0).map { it.kind } == listOf('-', '+', '+'))
        check(checkDiff("one\ntwo", "", 0).map { it.kind } == listOf('-', '-', '+'))
        for (text in listOf("\n", "one\n\n", "\r\none\r\n")) {
            checkDiff("", text, 1); checkDiff(text, "", 1)
        }
    }
    test("diff identical multiline HTTP requests and responses contain only equal lines") {
        for (text in listOf("GET / HTTP/1.1\r\nHost: example.test\r\nX-Dup: a\r\nX-Dup: a\r\n\r\n",
            "HTTP/1.1 200 OK\nContent-Type: text/plain\n\nbody\n\nend\n")) {
            check(checkDiff(text, text, text.count { it == '\n' } + 1).all { it.kind == ' ' })
        }
    }
    test("diff disjoint lines remove all of A before adding B in exact order") {
        val a = "old first\nold middle\nold last"; val b = "new first\nnew last"
        check(checkDiff(a, b, 0) == a.split('\n').map { Tools.DiffLine('-', it, null) } +
            b.split('\n').map { Tools.DiffLine('+', null, it) })
    }
    test("diff single insertions and deletions at start middle and end are minimal") {
        val original = listOf("start", "middle", "end")
        for (position in 0..original.size) {
            val edited = original.toMutableList().apply { add(position, "inserted") }.joinToString("\n")
            val added = checkDiff(original.joinToString("\n"), edited, 3)
            val removed = checkDiff(edited, original.joinToString("\n"), 3)
            check(added.count { it.kind == '+' } == 1 && added[position] == Tools.DiffLine('+', null, "inserted"))
            check(removed.count { it.kind == '-' } == 1 && removed[position] == Tools.DiffLine('-', "inserted", null))
        }
    }
    test("diff header and body edits preserve minimal reconstruction with duplicate headers and blanks") {
        val a = "POST / HTTP/1.1\r\nX-Dup: a\r\nX-Dup: a\r\nX-Old: 1\r\n\r\n\r\nold\r\n\r\nend\r\n"
        val b = "POST / HTTP/1.1\nX-Dup: a\nX-New: 2\nX-Dup: a\n\nnew\n\n\nend\n"
        val expected = referenceDiff(a, b)
        check(checkDiff(a, b, expected.count { it.kind == ' ' }) == expected)
    }
    test("diff exhaustive and seeded repeated-line cases exactly match the previous tie ordering") {
        val inputs = mutableListOf<String>()
        for (size in 1..6) for (bits in 0 until (1 shl size)) {
            inputs.add((0 until size).joinToString("\n") { if (bits and (1 shl it) == 0) "" else "X-Dup: a" })
        }
        for (a in inputs) for (b in inputs) {
            val expected = referenceDiff(a, b)
            check(checkDiff(a, b, expected.count { it.kind == ' ' }) == expected) { "Tie ordering changed for [$a] / [$b]" }
        }
        val random = java.util.Random(0)
        repeat(1000) {
            fun input() = List(1 + random.nextInt(16)) { listOf("", "X-Dup: a", "X-Dup: b", "body")[random.nextInt(4)] }.joinToString("\n")
            val a = input(); val b = input(); val expected = referenceDiff(a, b)
            check(checkDiff(a, b, expected.count { it.kind == ' ' }) == expected)
        }
    }
    test("diff 2000 by 2000 stress reconstructs minimal output within time and allocation bounds") {
        val allocation = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        check(allocation.isThreadAllocatedMemorySupported)
        val wasEnabled = allocation.isThreadAllocatedMemoryEnabled
        allocation.isThreadAllocatedMemoryEnabled = true
        try {
            // Warm the production paths before measuring all allocations, including split strings/output.
            repeat(8) { Tools.diff((0..63).joinToString("\n") { "a$it" }, (0..63).joinToString("\n") { "b$it" }) }
            val a = List(2000) { "line-$it" }
            val repeated = List(2000) { if (it % 2 == 0) "X-Dup: a" else "" }
            val cases = listOf(
                Triple("disjoint", List(2000) { "other-$it" }, 0),
                Triple("identical", a, 2000),
                Triple("shifted", a.drop(1) + a.first(), 1999),
                Triple("repeated", repeated.drop(1) + repeated.first(), 1999)
            )
            for ((name, b, equals) in cases) {
                val left = (if (name == "repeated") repeated else a).joinToString("\n"); val right = b.joinToString("\n")
                val threadId = currentThreadId()
                val before = allocation.getThreadAllocatedBytes(threadId); val start = System.nanoTime()
                val lines = Tools.diff(left, right)
                val elapsedMs = (System.nanoTime() - start) / 1_000_000
                val allocated = allocation.getThreadAllocatedBytes(threadId) - before
                // A quadratic Short/Int matrix alone would allocate 8/16 MB. The two
                // production IntArray work buffers total 16,008 bytes, plus small headers.
                check(allocated in 1 until 1024 * 1024) { "$name allocated $allocated bytes" }
                check(elapsedMs < 5000) { "$name diff took $elapsedMs ms" }
                check(lines.mapNotNull { it.left } == left.split('\n'))
                check(lines.mapNotNull { it.right } == right.split('\n'))
                check(lines.count { it.kind == ' ' } == equals)
                check(lines.size == 4000 - equals)
                if (equals == 0) check(lines.map { it.kind } == List(2000) { '-' } + List(2000) { '+' })
                println("Comparer stress $name: ${elapsedMs}ms, $allocated bytes total allocation (includes input lines/output)")
            }
        } finally { allocation.isThreadAllocatedMemoryEnabled = wasEnabled }
    }
    test("diff line/text caps and cancellation") {
        for (value in listOf("\n".repeat(2000), "x".repeat(Tools.MAX_TEXT + 1))) {
            reject { Tools.diff(value, "") }; reject { Tools.diff("", value) }
        }
        for ((a, b) in listOf("a" to "b", "same" to "same", "" to "")) {
            Thread.currentThread().interrupt()
            try {
                check(runCatching { Tools.diff(a, b) }.exceptionOrNull() is java.io.InterruptedIOException)
                check(Thread.currentThread().isInterrupted)
            } finally { Thread.interrupted() }
        }
    }
    test("History search covers URL, headers, both bodies and byte text case-insensitively") {
        val row = ProxyExchange(1, "POST", "https://example.test/Path", true, "now", dev.t4xsuite.proxy.ExchangeState.CAPTURED,
            request = "POST / HTTP/1.1\r\nX-Secret: HeaderValue\r\n\r\nRequestNeedle")
        row.responseHeaders = "HTTP/1.1 201 Created\r\nX-Response: MatchMe\r\n\r\n"
        row.responseBody = "ResponseNeedle café".toByteArray(Charsets.UTF_8); row.status = 201
        for (query in listOf("path", "headervalue", "requestneedle", "matchme", "responseneedle", "CAFÉ", "201", "")) check(Tools.matches(query, row))
        check(!Tools.matches("absent", row))
    }
    test("numeric ranges ascend/descend and handle Long edges without overflow") {
        check(Client.numberPayloads(1, 5, 2) == listOf("1", "3", "5"))
        check(Client.numberPayloads(3, 1, -1) == listOf("3", "2", "1"))
        check(Client.numberPayloads(Long.MAX_VALUE - 1, Long.MAX_VALUE, 2) == listOf((Long.MAX_VALUE - 1).toString()))
        check(Client.numberPayloads(Long.MIN_VALUE, Long.MIN_VALUE, -1) == listOf(Long.MIN_VALUE.toString()))
        check(Client.numberPayloads(1, 500, 1).size == 500)
        reject { Client.numberPayloads(1, 501, 1) }; reject { Client.numberPayloads(1, 2, 0) }; reject { Client.numberPayloads(1, 2, -1) }
    }
    test("wordlists have strict count/character/byte limits") {
        check(Client.wordPayloads("one\r\ntwo\n\n") == listOf("one", "two"))
        for (words in listOf("", "a\n".repeat(501), "a".repeat(4097), "a\u0000b", "世界")) reject { Client.wordPayloads(words) }
        check(Client.wordPayloads("x\ry") == listOf("x", "y"))
    }
    val template = "POST /user/§1§ HTTP/1.1\r\nHost: example.test\r\nContent-Length: 1\r\n\r\nid=§1§"
    test("paired markers replace all positions and recalculate body framing") {
        val raw = Client.fuzzRequest(template, "200", "https")
        check(raw.startsWith("POST https://example.test/user/200 HTTP/1.1") && raw.endsWith("id=200"))
        check("Content-Length: 6\r\n" in raw)
        for (bad in listOf(template.replace("§", ""), template.dropLast(1), template + "§")) reject { Client.fuzzRequest(bad, "1", "https") }
        for (bad in listOf("a\r\nb", "\u0000", "世界", "§", "x".repeat(4097))) reject { Client.fuzzRequest(template, bad, "https") }
    }
    test("Intruder cannot alter origin, scheme or method") {
        for (raw in listOf("GET https://§example.test§/ HTTP/1.1\r\nHost: §example.test§\r\n\r\n",
            "GET §https§://example.test/ HTTP/1.1\r\nHost: example.test\r\n\r\n",
            "§GET§ https://example.test/ HTTP/1.1\r\nHost: example.test\r\n\r\n",
            "GET https://example.test/ HTTP/§1.1§\r\nHost: example.test\r\n\r\n")) {
            reject { Client.fuzzRequest(raw, if (raw.startsWith("§")) "POST" else if ("§https§" in raw) "http" else if ("§1.1§" in raw) "2" else "other.test", "https") }
        }
        // An HTTP/2 draft keeps its version through substitution: only a version change is rejected.
        val h2 = Client.fuzzRequest("GET https://example.test/§1§ HTTP/2\r\nHost: example.test\r\n\r\n", "ok", "https")
        check(h2.startsWith("GET https://example.test/ok HTTP/2\r\n")) { h2 }
    }
    fun readHead(socket: java.net.Socket): String {
        socket.soTimeout = 5000; val bytes = ByteArrayOutputStream()
        while (!bytes.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
            val b = socket.getInputStream().read(); check(b >= 0 && bytes.size() < 32768); bytes.write(b)
        }
        return bytes.toString("ISO-8859-1")
    }
    fun fixture(count: Int, size: Int = 2, block: (String, MutableList<String>, MutableList<Long>) -> Unit) {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 8000
            val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
            val times = java.util.Collections.synchronizedList(mutableListOf<Long>())
            val failure = AtomicReference<Throwable>()
            val worker = Thread {
                try { repeat(count) {
                    server.accept().use { socket ->
                        requests.add(readHead(socket)); times.add(System.nanoTime())
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: $size\r\n\r\n".toByteArray())
                            write(ByteArray(size) { 65 }); flush()
                        }
                    }
                } } catch (e: Throwable) { failure.set(e) }
            }.apply { isDaemon = true; start() }
            try { block("GET /user/§1§ HTTP/1.1\r\nHost: 127.0.0.1:${server.localPort}\r\n\r\n", requests, times) }
            finally { server.close(); worker.join(9000) }
            check(!worker.isAlive && failure.get() == null) { "Fixture failure: ${failure.get()}" }
        }
    }
    test("Intruder is sequential, paced, captured and single-use") {
        fixture(3) { raw, requests, times ->
            val rows = mutableListOf<Client.FuzzResult>(); val run = Client.FuzzRun(raw, listOf("1", "2", "3"), "http", 150)
            run.execute { rows.add(it) }
            check(requests.map { it.substringBefore(" HTTP") } == listOf("GET /user/1", "GET /user/2", "GET /user/3"))
            check(times.zipWithNext().all { (a, b) -> (b - a) / 1_000_000 >= 140 })
            check(rows.size == 3 && rows.all { it.status == 200 && it.length > 2 && it.raw!!.endsWith("AA") && it.elapsedMs >= 0 && it.error == null })
            reject { run.execute {} }
        }
    }
    test("preflight validates every payload and delay before opening a socket") {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val raw = "GET /§1§ HTTP/1.1\r\nHost: 127.0.0.1:${server.localPort}\r\n\r\n"
            reject { Client.FuzzRun(raw, listOf("1", "bad\r\n"), "http", 150).execute {} }
            for (delay in listOf(0L, 149L, 301L)) reject { Client.FuzzRun(raw, listOf("1"), "http", delay).execute {} }
            reject { Client.FuzzRun(raw, List(501) { "1" }, "http", 150).execute {} }
            server.soTimeout = 200; check(runCatching { server.accept() }.exceptionOrNull() is java.net.SocketTimeoutException)
            val run = Client.FuzzRun(raw, listOf("1"), "http", 150); run.cancel(); run.execute { error("cancelled result") }
        }
    }
    test("Stop interrupts the active socket and prevents subsequent sends") {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val run = Client.FuzzRun("GET /§1§ HTTP/1.1\r\nHost: 127.0.0.1:${server.localPort}\r\n\r\n", listOf("1", "2"), "http", 150)
            val failure = AtomicReference<Throwable>()
            val worker = Thread { try { run.execute { error("late result after Stop") } } catch (e: Throwable) { failure.set(e) } }.apply { isDaemon = true; start() }
            server.accept().use { socket -> readHead(socket); run.cancel(); worker.join(2500); check(!worker.isAlive && failure.get() == null) }
            server.soTimeout = 200; check(runCatching { server.accept() }.exceptionOrNull() is java.net.SocketTimeoutException)
            check(run.isCancelled)
        }
    }
    test("retained response budget evicts oldest raw captures but keeps metadata") {
        fixture(18, 1024 * 1024) { raw, _, _ ->
            val rows = mutableListOf<Client.FuzzResult>()
            Client.FuzzRun(raw, (1..18).map { it.toString() }, "http", 150).execute { rows.add(it) }
            check(rows.size == 18 && rows.first().raw == null && rows.last().raw != null)
            check(rows.all { it.status == 200 && it.length > 1024 * 1024 })
            check(rows.sumOf { (it.raw?.length ?: 0) * 2L } <= Client.MAX_FUZZ_RETAINED)
        }
    }
    println("$passed workbench behavioral groups passed.")
}
