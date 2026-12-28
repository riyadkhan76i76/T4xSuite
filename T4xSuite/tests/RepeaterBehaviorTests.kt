package dev.t4xsuite.contracts.repeaterbehavior

import dev.t4xsuite.proxy.HttpMessageEditor as Editor
import dev.t4xsuite.proxy.RepeaterClient as Client
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.DeflaterOutputStream
import dev.t4xsuite.tests.ResponseCompressionFixtures

fun runTests() {
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS Repeater upgrade: $name") }
    fun convert(text: String) = Editor.fromCurl(text) ?: error("Not imported: $text")
    fun body(raw: String) = raw.substringAfter("\r\n\r\n")
    fun reject(text: String) { check(runCatching { Editor.request(text, repeaterScheme = "https") }.isFailure) { "Accepted unsafe input: $text" } }
    fun response(bytes: ByteArray, type: String = "application/json", encoding: String = ""): String =
        "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
            (if (encoding.isEmpty()) "" else "Content-Encoding: $encoding\r\n") + "\r\n" + bytes.toString(Charsets.ISO_8859_1)
    val json = "{\"message\":\"héllo 世界\",\"ok\":true}"
    val bytes = json.toByteArray(Charsets.UTF_8)
    test("smart decoding stops above 512 KiB before gzip JSON or image projection") {
        val cap = dev.t4xsuite.proxy.WorkbenchTools.SMART_DECODE_BYTES
        for (type in listOf("application/json", "image/png", "text/plain")) {
            val head = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Encoding: gzip\r\n\r\n"
            val response = Client.capture(head + "x".repeat(cap + 1 - head.length))
            check(response.largePayload && response.decodedBodyBytes == null && response.textBody == null)
            check(response.rawBodyBytes.isEmpty() && response.imageBytes() == null)
            check(response.prettyText == response.displayText && "Content-Type: $type" in response.prettyText)
        }
        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n"
        val atThreshold = Client.capture(head + "x".repeat(cap - head.length))
        check(!atThreshold.largePayload && atThreshold.decodedBodyBytes != null)
    }
    test("origin-form and URL scheme retained") {
        val result = convert("curl 'http://example.test:8080/api?q=one'")
        check(result.scheme == "http" && result.raw.startsWith("GET /api?q=one HTTP/1.1\r\n"))
        check("Host: example.test:8080\r\n" in result.raw)
        check(Editor.request(result.raw, repeaterScheme = result.scheme).startsWith("GET http://example.test:8080/api?q=one HTTP/1.1"))
    }
    test("cURL sends exact origin-form bytes directly to a loopback fixture") {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val received = java.util.concurrent.atomic.AtomicReference<String>()
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
            val worker = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = socket.getInputStream()
                        val captured = ByteArrayOutputStream()
                        while (!captured.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
                            val byte = input.read(); check(byte >= 0 && captured.size() < 32768); captured.write(byte)
                        }
                        val head = captured.toString("ISO-8859-1")
                        val length = head.split("\r\n").first { it.startsWith("Content-Length:") }.substringAfter(':').trim().toInt()
                        repeat(length) { val byte = input.read(); check(byte >= 0); captured.write(byte) }
                        received.set(captured.toString("ISO-8859-1"))
                        socket.getOutputStream().apply { write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok".toByteArray()); flush() }
                    }
                } catch (problem: Throwable) { failure.set(problem) }
            }.apply { isDaemon = true; start() }
            val result = Client.send(Editor.request("curl 'http://127.0.0.1:${server.localPort}/api?q=one' -X PATCH --data-raw 'hello'"))
            worker.join(6000)
            check(!worker.isAlive && failure.get() == null)
            check(result.endsWith("\r\n\r\nok"))
            check(received.get().startsWith("PATCH /api?q=one HTTP/1.1\r\n") && body(received.get()) == "hello")
        }
    }
    test("single/double quotes, continuations and explicit method") {
        val result = convert("curl \\\n 'https://example.test/api' \\\r\n -X PATCH -H 'Content-Type: application/json' --data-raw \"{\\\"ok\\\":true}\"")
        check(result.raw.startsWith("PATCH /api HTTP/1.1"))
        check(body(result.raw) == "{\"ok\":true}")
        check(Editor.request("curl https://example.test -I").startsWith("HEAD https://example.test/ HTTP/1.1"))
    }
    test("short attached and long equals options") {
        val result = convert("curl --url=https://example.test -XPOST -H'X-Test: yes' --data=one -d'two'")
        check("X-Test: yes\r\n" in result.raw && body(result.raw) == "one&two")
    }
    test("ANSI-C newlines, quotes and literal Unicode become exact bytes") {
        val result = convert("curl https://example.test --data-binary $'line\\nquote\\\'\\t\\u00e9'")
        check(body(result.raw).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8) == "line\nquote'\té")
        val binary = convert("curl https://example.test --data-binary $'\\xff\\200'")
        check(body(binary.raw).toByteArray(Charsets.ISO_8859_1).contentEquals(byteArrayOf(-1, -128)))
    }
    test("raw at-sign and UTF-8 content length") {
        check(body(convert("curl https://example.test --data-raw '@literal'").raw) == "@literal")
        check("Content-Length: 0\r\n" in convert("curl https://example.test --data ''").raw)
        val raw = convert("curl https://example.test --data-raw '$json'").raw
        check(body(raw).toByteArray(Charsets.ISO_8859_1).contentEquals(bytes))
        check("Content-Length: ${bytes.size}\r\n" in raw)
    }
    test("URL encoding and GET query joining") {
        val raw = convert("curl 'https://example.test/a?old=1' -G --data-urlencode 'q=two words' --data-urlencode 'é'").raw
        check(raw.startsWith("GET /a?old=1&q=two%20words&%C3%A9 HTTP/1.1"))
        check(body(raw).isEmpty())
    }
    test("literal multipart boundary and body framing agree") {
        val raw = convert("curl https://example.test --form 'name=one' -F 'other=two'").raw
        val boundary = raw.substringAfter("boundary=").substringBefore("\r\n")
        check(body(raw).startsWith("--$boundary\r\n") && body(raw).endsWith("--$boundary--\r\n"))
        check("name=\"name\"\r\n\r\none" in body(raw))
        Editor.request(raw, repeaterScheme = "https")
        check("name=\"field[name]\"" in convert("curl https://example.test --form 'field[name]=value'").raw)
    }
    test("user agent, referer, cookies and Basic authorization") {
        val raw = convert("curl https://example.test -A 'Test Agent' -e https://example.test/start -b 'a=1; b=2' -u 'name:secret'").raw
        for (field in listOf("User-Agent: Test Agent", "Referer: https://example.test/start", "Cookie: a=1; b=2", "Authorization: Basic bmFtZTpzZWNyZXQ=")) check(field in raw)
    }
    test("cURL import adds curl-style default User-Agent and Accept unless overridden or cleared") {
        val imported = convert("curl 'https://httpbingo.org/get?project=T4xSuite&test=http2'").raw
        check(imported.startsWith("GET /get?project=T4xSuite&test=http2 HTTP/1.1\r\n")) { imported }
        check("User-Agent: T4xSuite/1.4\r\n" in imported) { imported }
        check("Accept: */*\r\n" in imported) { imported }
        // -A and an explicit field override the default without duplication.
        val agent = convert("curl https://example.test/a -A 'Custom UA'").raw
        check("User-Agent: Custom UA\r\n" in agent && "T4xSuite/1.4" !in agent) { agent }
        val header = convert("curl https://example.test/a -H 'User-Agent: Header UA'").raw
        check("User-Agent: Header UA\r\n" in header && "T4xSuite/1.4" !in header) { header }
        val accept = convert("curl https://example.test/a -H 'Accept: application/json'").raw
        check("Accept: application/json\r\n" in accept && "Accept: */*" !in accept) { accept }
        // Explicit removal (-H "Name:", -A "") and an intentionally empty field (Name;)
        // never synthesize the default again.
        for (command in listOf("curl https://example.test/a -H 'User-Agent:'",
            "curl https://example.test/a -H 'User-Agent;'", "curl https://example.test/a -A ''")) {
            val raw = convert(command).raw
            check("T4xSuite/1.4" !in raw) { command }
            check(Regex("(?i)user-agent:").findAll(raw).count() <= 1) { command }
        }
        for (command in listOf("curl https://example.test/a -H 'Accept:'", "curl https://example.test/a -H 'Accept;'")) {
            val raw = convert(command).raw
            check("Accept: */*" !in raw) { command }
            check(Regex("(?i)accept:").findAll(raw).count() <= 1) { command }
        }
        // Raw manually edited Repeater text receives no injected defaults.
        val manual = Editor.request("GET https://example.test/a HTTP/1.1\nHost: example.test")
        check("User-Agent:" !in manual && "Accept:" !in manual) { manual }
    }
    test("import-only flags retain security policy") {
        val raw = convert("curl https://example.test -I -G -L --compressed -k").raw
        check(raw.startsWith("HEAD / HTTP/1.1") && "Accept-Encoding: gzip, deflate" in raw)
        check("curl" !in raw && "--compressed" !in raw)
        val custom = convert("curl https://example.test --compressed -H 'Accept-Encoding: br' -kL").raw
        check("Accept-Encoding: br" in custom && "gzip, deflate" !in custom)
    }
    test("all named long options are accepted") {
        val raw = convert("curl --url https://example.test --request PUT --header 'X-Test: yes' --data-binary 'literal' --user-agent Agent --referer https://example.test --cookie a=1 --user name:secret --location --insecure").raw
        check(raw.startsWith("PUT / HTTP/1.1") && body(raw) == "literal")
        check(convert("curl https://example.test --head --get").raw.startsWith("HEAD / HTTP/1.1"))
    }
    test("cURL preserves ordered benign duplicate headers") {
        val raw = convert("curl https://example.test -H 'X-A: a' -H 'X-A: b'").raw
        check("X-A: a\r\nX-A: b\r\n" in raw)
    }
    test("files, shell expansion, unknown flags and ambiguous targets fail closed") {
        for (command in listOf("curl https://example.test --data @/private/file", "curl https://example.test --data-binary @-",
            "curl https://example.test --form name=@file", "curl https://example.test --data-urlencode name@file",
            "curl https://example.test -b cookiefile", "curl https://example.test --data-binary @'file with space'",
            "curl https://example.test https://other.test", "curl https://user:pass@example.test", "curl file:///private/file",
            "curl https://example.test; touch secret", "curl https://example.test --data \"\u0024(HOME)\"",
            "curl https://example.test --data 'unfinished", "curl https://example.test -H 'Host: other.test'",
            "curl https://example.test -H 'Transfer-Encoding: chunked'", "curl https://example.test -H 'Content-Length: 0' -H 'Content-Length: 0'",
            "curl https://example.test -H $'X-Test: value\\r\\nInjected: yes'", "curl https://example.test --data-binary $'\\0'",
            "curl https://example.test --frobnicate", "curl https://example.test -Hzz", "curl https://example.test -P x")) reject(command)
    }
    test("value-taking import-only flags consume their value instead of the URL") {
        // --resolve/--connect-to/proxy/output values must never be imported as the target URL.
        val raw = convert("curl --resolve example.test:443:127.0.0.1 --connect-to example.test:443:127.0.0.1:8443 " +
            "-x http://127.0.0.1:8080 -o /tmp/out.bin -m 5 --retry 2 --cacert /tmp/ca.pem " +
            "-w '%{http_code}' -D /tmp/h.txt --limit-rate 1M -r 0-99 https://example.test/api").raw
        check(raw.startsWith("GET /api HTTP/1.1\r\n")) { raw }
        check("Host: example.test\r\n" in raw && "127.0.0.1" !in raw)
    }
    test("boolean flags never swallow the following token") {
        val raw = convert("curl -v -i -s -S -k -L --compressed --tr-encoding -g -f -N -4 -6 --raw --no-keepalive " +
            "--tcp-nodelay --path-as-is --tlsv1.2 --ssl-reqd https://example.test/x").raw
        check(raw.startsWith("GET /x HTTP/1.1\r\n") && "Host: example.test\r\n" in raw) { raw }
        check("Accept-Encoding: gzip, deflate\r\n" in raw)
        val separated = convert("curl https://example.test/a --verbose --insecure --location --silent").raw
        check(separated.startsWith("GET /a HTTP/1.1\r\n"))
    }
    test("clustered short flags stop at the first value-taking flag") {
        check(convert("curl -vkXPOST https://example.test/a").raw.startsWith("POST /a HTTP/1.1\r\n"))
        val header = convert("curl -vkH 'Accept: */*' https://example.test/a").raw
        check("Accept: */*\r\n" in header)
        check(body(convert("curl -sd'{\"a\":1}' https://example.test/a").raw) == "{\"a\":1}")
        check("Authorization: Basic YWRtaW46MTIz\r\n" in convert("curl -suadmin:123 https://example.test/a").raw)
        check("User-Agent: UA\r\n" in convert("curl -A'UA' https://example.test/a").raw)
        // A long option is never cluster-expanded.
        reject("curl --verboseX https://example.test/a")
    }
    test("prefix accepts sudo, env assignments, absolute paths and curl.exe") {
        for (command in listOf("  curl https://example.test/a", "sudo curl https://example.test/a",
            "env FOO=bar curl https://example.test/a", "/usr/bin/curl https://example.test/a",
            "CURL https://example.test/a", "curl.exe https://example.test/a")) {
            check(convert(command).raw.startsWith("GET /a HTTP/1.1\r\n")) { command }
        }
        check(Editor.fromCurl("wget https://example.test/a") == null)
        check(Editor.isCurlCommand("sudo curl -v https://example.test") && !Editor.isCurlCommand("curly braces"))
    }
    test("Windows CMD and PowerShell continuations and caret escapes") {
        val cmd = convert("curl ^\r\n  https://example.test/a ^\r\n  -H \"X-Test: yes\" ^\r\n  -d \"a=1^&b=2\"").raw
        check(cmd.startsWith("POST /a HTTP/1.1\r\n") && body(cmd) == "a=1^&b=2") { cmd }
        // Unquoted CMD metacharacters are escaped with a caret and become literal single characters.
        val escaped = convert("curl https://example.test/a -d a=1^&b=2^|c^^d").raw
        check(body(escaped) == "a=1&b=2|c^d") { body(escaped) }
        val ps = convert("curl `\n  https://example.test/a `\n  -X PUT").raw
        check(ps.startsWith("PUT /a HTTP/1.1\r\n")) { ps }
        val doubled = convert("curl https://example.test/a -d \"say \"\"hi\"\"\"").raw
        check(body(doubled) == "say \"hi\"") { body(doubled) }
    }
    test("adjacent concatenated quotes join into one token") {
        val raw = convert("curl 'https://example.test/a'\"'\"'b'").raw
        check(raw.startsWith("GET /a'b HTTP/1.1\r\n")) { raw }
    }
    test("protocol flags select HTTP/2, HTTP/1.1 and HTTP/1.0") {
        for (flag in listOf("--http2", "--http2-prior-knowledge", "--http3", "--http3-only")) {
            check(convert("curl $flag https://example.test/a").raw.startsWith("GET /a HTTP/2\r\n")) { flag }
        }
        check(convert("curl --http1.1 https://example.test/a").raw.startsWith("GET /a HTTP/1.1\r\n"))
        check(convert("curl --http1.0 https://example.test/a").raw.startsWith("GET /a HTTP/1.0\r\n"))
    }
    test("Chrome DevTools copy keeps one Content-Type and exact ANSI-C body") {
        val raw = convert("curl 'https://example.test/v1/test' \\\n" +
            "  -H 'content-type: application/json' \\\n" +
            "  --data-raw $'{\"a\":1}\\n' \\\n" +
            "  --compressed").raw
        check(raw.startsWith("POST /v1/test HTTP/1.1\r\n")) { raw }
        check(Regex("(?i)content-type:").findAll(raw).count() == 1) { raw }
        check(body(raw) == "{\"a\":1}\n")
    }
    test("--json sets POST, body and default JSON headers only when absent") {
        val raw = convert("curl --json '{\"a\":1}' https://example.test/a").raw
        check(raw.startsWith("POST /a HTTP/1.1\r\n") && body(raw) == "{\"a\":1}") { raw }
        check("Content-Type: application/json\r\n" in raw && "Accept: application/json\r\n" in raw)
        val custom = convert("curl --json '{\"a\":1}' -H 'Content-Type: application/vnd.x+json' -H 'Accept: text/plain' " +
            "https://example.test/a").raw
        check(Regex("(?i)content-type:").findAll(custom).count() == 1 && "Accept: text/plain\r\n" in custom)
        check("Content-Type: application/vnd.x+json\r\n" in custom)
        check(convert("curl --json '{}' -X PUT https://example.test/a").raw.startsWith("PUT /a HTTP/1.1\r\n"))
    }
    test("--oauth2-bearer and Basic auth never override an explicit Authorization header") {
        check("Authorization: Bearer tok123\r\n" in convert("curl --oauth2-bearer tok123 https://example.test/a").raw)
        val explicit = convert("curl --oauth2-bearer tok123 -H 'Authorization: Custom x' https://example.test/a").raw
        check("Authorization: Custom x\r\n" in explicit && "Bearer" !in explicit)
        check("Authorization: Basic dXNlcjo=\r\n" in convert("curl -u user https://example.test/a").raw)
    }
    test("derived headers never duplicate an explicit one and pseudo-headers are skipped") {
        val raw = convert("curl https://example.test/a -A 'UA' -H 'User-Agent: Mine' -e https://ref.test/ " +
            "-H 'Referer: https://mine.test/' -b 'a=1' -H 'Cookie: b=2'").raw
        check(Regex("(?i)user-agent:").findAll(raw).count() == 1 && "User-Agent: Mine\r\n" in raw)
        check(Regex("(?i)referer:").findAll(raw).count() == 1 && "Referer: https://mine.test/\r\n" in raw)
        check(Regex("(?i)cookie:").findAll(raw).count() == 1 && "Cookie: b=2\r\n" in raw)
        val pseudo = convert("curl https://example.test/a -H ':method: GET' -H 'X-Test;'").raw
        check(":method" !in pseudo && "X-Test: \r\n" in pseudo) { pseudo }
    }
    test("-I, -G, -T and -X precedence and query joining") {
        check(convert("curl -I https://example.test/a").raw.startsWith("HEAD /a HTTP/1.1\r\n"))
        check(convert("curl -I -X POST https://example.test/a").raw.startsWith("POST /a HTTP/1.1\r\n"))
        check(convert("curl -G -d 'q=test' --data-urlencode 'msg=hello world' https://example.test/a").raw
            .startsWith("GET /a?q=test&msg=hello%20world HTTP/1.1\r\n"))
        check(convert("curl -T file.bin https://example.test/a").raw.startsWith("PUT /a HTTP/1.1\r\n"))
        val join = convert("curl -G -d 'b=2' 'https://example.test/a?x=1'").raw
        check(join.startsWith("GET /a?x=1&b=2 HTTP/1.1\r\n")) { join }
    }
    test("scheme-less URLs default to HTTP unless the authority uses port 443") {
        check(convert("curl example.test/path").raw.startsWith("GET /path HTTP/1.1\r\n"))
        check(convert("curl example.test/path").scheme == "http")
        check(convert("curl example.test:443/path").scheme == "https")
        check(convert("curl example.test:8443/path").scheme == "http")
    }
    test("interception stays same-origin and raw Latin-1 stays unchanged") {
        val original = "POST https://example.test/ HTTP/1.1\r\nHost: example.test\r\nContent-Length: 1\r\n\r\né"
        check(body(Editor.request(original)) == "é")
        check(runCatching { Editor.request("curl https://other.test", original) }.isFailure)
        check(runCatching { Editor.request("GET / HTTP/1.1\r\nHost: example.test\r\n\r\n") }.isFailure)
        reject("GET / HTTP/1.1\r\nHost: example.test\r\nHost: other.test\r\n\r\n")
        reject("curl https://example.test --data '" + "x".repeat(1024 * 1024 + 1) + "'")
    }
    test("UTF-8 and ISO-8859-1 decode without changing headers") {
        val raw = response(bytes, "application/json; charset=utf-8")
        val shown = Client.display(raw)
        check(shown.startsWith(raw.substringBefore("\r\n\r\n") + "\r\n\r\n") && shown.endsWith(json))
        check(Client.display(response(byteArrayOf(99, 97, 102, -23), "text/plain; charset=ISO-8859-1")).endsWith("café"))
        check(Client.display(response("<svg><text>safe</text></svg>".toByteArray(), "image/svg+xml")).endsWith("<svg><text>safe</text></svg>"))
    }
    test("gzip and deflate decode with original encoding headers") {
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
        val deflate = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(bytes) } }.toByteArray()
        for ((encoded, name) in listOf(gzip to "gzip", deflate to "deflate")) {
            val raw = response(encoded, encoding = name)
            val shown = Client.display(raw)
            check(shown.endsWith(json) && "Content-Encoding: $name\r\n" in shown && "$name decoded" in shown)
            check(body(raw) == encoded.toString(Charsets.ISO_8859_1))
        }
    }
    test("Brotli and Zstandard decode to Pretty within the smart decode threshold") {
        val cap = dev.t4xsuite.proxy.WorkbenchTools.SMART_DECODE_BYTES
        for (fixture in ResponseCompressionFixtures.all) {
            val name = " ${fixture.encoding.uppercase()} ; ignored=yes "
            val raw = response(fixture.json, encoding = name)
            val retained = Client.capture(raw)
            check(retained.textBody == ResponseCompressionFixtures.JSON && "\"ok\": true" in retained.prettyText)
            check("decoded" in retained.prettyText && retained.rawText == raw && retained.rawBodyBytes.contentEquals(fixture.json))
            val html = Client.capture(response(fixture.html, "text/html", name))
            check(html.textBody == ResponseCompressionFixtures.HTML && Client.staticHtml(html.textBody!!) == ResponseCompressionFixtures.HTML)
            for (bad in listOf(fixture.json.copyOf(8), fixture.bomb)) {
                val invalid = Client.capture(response(bad, encoding = name))
                check(invalid.decodedBodyBytes == null && "hex view" in invalid.prettyText)
            }
            val nativeAvailable = dev.t4xsuite.core.NativeCore.isAvailable.getAndSet(false)
            try {
                val unavailable = Client.capture(raw)
                check(unavailable.decodedBodyBytes == null && "hex view" in unavailable.prettyText)
                check(unavailable.decodeFailure?.contains("native decoder unavailable") == true)
                check(unavailable.metadataOnly().decodeFailure == unavailable.decodeFailure)
            } finally { dev.t4xsuite.core.NativeCore.isAvailable.set(nativeAvailable) }
            val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Encoding: $name\r\n\r\n"
            val atThreshold = Client.capture(head + fixture.json.toString(Charsets.ISO_8859_1) + "x".repeat(cap - head.length - fixture.json.size))
            check(!atThreshold.largePayload && "hex view" in atThreshold.prettyText)
            val large = Client.capture(head + "x".repeat(cap + 1 - head.length))
            check(large.largePayload && large.decodedBodyBytes == null && large.prettyText.startsWith(head))
        }
    }
    test("large gzip, deflate, Brotli and Zstandard decode only the bounded Pretty prefix") {
        val max = dev.t4xsuite.proxy.WorkbenchTools.MAX_TEXT
        val plain = ("{\"ok\":true,\"pad\":\"" + "x".repeat(600 * 1024) + "\"}").toByteArray()
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(plain) } }.toByteArray()
        val deflate = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(plain) } }.toByteArray()
        val sources = listOf(gzip + ByteArray(600 * 1024) { 65 } to "gzip",
            deflate + ByteArray(600 * 1024) { 65 } to "deflate") +
            ResponseCompressionFixtures.all.map { it.bomb + ByteArray(600 * 1024) { 65 } to it.encoding }
        for ((wire, encoding) in sources) {
            check(wire.size > dev.t4xsuite.proxy.WorkbenchTools.SMART_DECODE_BYTES)
            val header = "HTTP/1.1 200 OK\r\nContent-Type: ${if (encoding == "br" || encoding == "zstd") "text/plain" else "application/json"}\r\nContent-Encoding: $encoding\r\n\r\n"
            val compressedPrefix = wire.copyOf(minOf(wire.size, max))
            val decoded = Client.captureLargePrefix(header, compressedPrefix, wire.size)
                ?: error("Large $encoding prefix was not handled")
            check(decoded.capturedSize > dev.t4xsuite.proxy.WorkbenchTools.SMART_DECODE_BYTES)
            check(decoded.decodedBodyBytes?.size == max && decoded.textBody != null)
            check(decoded.rawBodyBytes.size <= max && decoded.prettyText.startsWith(header))
            if (encoding == "gzip" || encoding == "deflate") check(decoded.textBody!!.startsWith("{\"ok\":true"))
            val chunkedHeader = header.replace("\r\n\r\n", "\r\nTransfer-Encoding: chunked\r\n\r\n")
            val chunked = (wire.size.toString(16) + ";stage=first\r\n").toByteArray() + wire
            val chunkedPreview = Client.captureLargePrefix(chunkedHeader, chunked.copyOf(max), wire.size)
            check(chunkedPreview?.decodedBodyBytes?.contentEquals(decoded.decodedBodyBytes) == true)
            check(Client.captureLargePrefix("HTTP/1.1 103 Early Hints\r\n\r\n" + header,
                compressedPrefix, wire.size)?.decodedBodyBytes?.contentEquals(decoded.decodedBodyBytes) == true)
        }
        val directory = java.nio.file.Files.createTempDirectory(java.io.File("build").toPath(), "repeater-prefix-").toFile()
        val spool = dev.t4xsuite.proxy.RepeaterBodySpool(directory)
        try {
            val header = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Encoding: gzip\r\n\r\n"
            spool.write(header.toByteArray() + gzip + ByteArray(600 * 1024) { 65 })
            spool.finish()
            check(spool.length > dev.t4xsuite.proxy.WorkbenchTools.SMART_DECODE_BYTES)
            check(spool.readPrefix(header.length, max).size == max)
        } finally {
            spool.close(); dev.t4xsuite.proxy.RepeaterBodySpool.purgeDirectory(directory)
            directory.listFiles()?.forEach { it.delete() }; directory.delete()
        }
    }
    test("Repeater rotating segments invalidate evicted spans and final purge truncates both files") {
        val directory = java.nio.file.Files.createTempDirectory(java.io.File("build").toPath(), "repeater-rotate-").toFile()
        val payload = ByteArray(16 * 1024 * 1024) { 65 }
        val captures = mutableListOf<dev.t4xsuite.proxy.RepeaterBodySpool>()
        try {
            repeat(5) { index ->
                val capture = dev.t4xsuite.proxy.RepeaterBodySpool(directory)
                capture.write(payload); capture.finish(); captures += capture
                if (index == 0) check(capture.readChunk(0, 8).contentEquals(ByteArray(8) { 65 }))
            }
            check(captures.first().readChunk(0, 8).isEmpty())
            check(directory.listFiles()!!.filter { it.name.startsWith("segment_") }.sumOf { it.length() } <= 64L * 1024 * 1024)
            dev.t4xsuite.proxy.RepeaterBodySpool.purgeDirectory(directory)
            check(captures.last().readChunk(0, 8).isEmpty())
            check(directory.listFiles()!!.filter { it.name.startsWith("segment_") }.all { it.length() == 0L })
        } finally {
            captures.forEach { it.close() }; dev.t4xsuite.proxy.RepeaterBodySpool.purgeDirectory(directory)
            directory.listFiles()?.forEach { it.delete() }; directory.delete()
        }
    }
    test("chunked body decodes and trailers remain visible") {
        val raw = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\nX-Digest: yes\r\n\r\n"
        val shown = Client.display(raw)
        check("dechunked" in shown && "hello" in shown && "X-Digest: yes" in shown)
    }
    test("binary, unsupported encodings and invalid UTF-8 use safe hex") {
        for ((raw, expected) in listOf(response(byteArrayOf(0, -1, 65), "image/png") to "00 FF 41",
            response(byteArrayOf(-1), "text/plain; charset=utf-8") to "FF",
            response(byteArrayOf(1, 2, 3), encoding = "br") to "01 02 03",
            response(byteArrayOf(4, 5, 6), encoding = "zstd") to "04 05 06",
            response(byteArrayOf(1, 2), encoding = "gzip") to "01 02")) {
            val shown = Client.display(raw)
            check(shown.startsWith("HTTP/1.1 200 OK\r\n") && "hex view" in shown && expected in shown)
        }
    }
    test("decompression bombs and truncated captures stay bounded") {
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(ByteArray(Client.MAX_RESPONSE + 1) { 65 }) } }.toByteArray()
        check("hex view" in Client.display(response(gzip, encoding = "gzip")))
        val shown = Client.display(response(ByteArray(Client.MAX_RESPONSE - 1024) { 65 }, "text/plain"))
        check(shown.length < 1024 && shown.startsWith("HTTP/1.1 200 OK\r\n"))
        val marked = Client.display(response(byteArrayOf(0, 1), encoding = "gzip").padEnd(Client.MAX_RESPONSE, 'x') + "\n[Response capture truncated at 2 MiB]")
        check(marked.startsWith("HTTP/1.1 200 OK\r\n") && "Response capture truncated" in marked)
        val hex = Client.display(response(ByteArray(64 * 1024) { 0 }, "application/octet-stream"))
        check("Hex preview truncated" in hex && hex.length < Client.MAX_DISPLAY + 1024)
        val unicode = Client.display(response(("x".repeat(Client.MAX_DISPLAY - 1) + "😀tail").toByteArray(), "text/plain"))
        check(!unicode.substringBefore("\n[Display truncated").last().isHighSurrogate() && '\ufffd' !in unicode)
    }
    test("informational headers, no-body responses and status-like body text") {
        val raw = "HTTP/1.1 100 Continue\r\n\r\n" + response("HTTP/1.1 500 body text".toByteArray(), "text/plain")
        check(Client.display(raw).startsWith("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK"))
        check(Client.display(raw).endsWith("HTTP/1.1 500 body text"))
        check(Client.display("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n", "HEAD").endsWith("\r\n\r\n"))
        val manyHeads = ("HTTP/1.1 103 Early Hints\r\nX-Hint: " + "a".repeat(32000) + "\r\n\r\n").repeat(8)
        check(Client.display(manyHeads + response("done".toByteArray(), "text/plain")).startsWith(manyHeads + "HTTP/1.1 200 OK"))
    }
    test("retained wire, informational headers and binary body are byte-exact") {
        val bodyBytes = ByteArray(256) { it.toByte() }
        val raw = "HTTP/1.1 103 Early Hints\r\nX-Hint: yes\r\n\r\n" + response(bodyBytes, "application/octet-stream")
        val retained = Client.capture(raw)
        check(retained.rawText == raw && retained.wireBytes.contentEquals(raw.toByteArray(Charsets.ISO_8859_1)))
        check(retained.rawHeaders == raw.substringBeforeLast("\r\n\r\n") + "\r\n\r\n")
        check(retained.rawBodyBytes.contentEquals(bodyBytes) && retained.decodedBodyBytes!!.contentEquals(bodyBytes))
        check(retained.isBinary && !retained.truncated && retained.textBody == null)
        check(retained.hexText().startsWith("00000000  48 54 54 50 2F 31 2E 31") && "|HTTP/1.1" in retained.hexText())
    }
    test("Pretty JSON is indented without changing Raw or decoded text") {
        val raw = response(bytes)
        val retained = Client.capture(raw)
        check(retained.prettyText.startsWith(retained.rawHeaders))
        check("\n  \"message\": \"héllo 世界\",\n  \"ok\": true\n" in retained.prettyText)
        check(retained.textBody == json && retained.rawText == raw && retained.rawBodyBytes.contentEquals(bytes))
        val exact = Client.capture(response("{\"n\":1e+04,\"n\":2,\"html\":\"<b>\"}".toByteArray()))
        check("1e+04" in exact.prettyText && "\"n\": 2" in exact.prettyText && "<b>" in exact.prettyText)
    }
    test("Pretty rejects malformed, lenient and multiple JSON documents") {
        for (text in listOf("{'x':1}", "{\"x\":NaN}", "[1,]", "{} {}", "{x:1}", "//note\n{}", "hello", "\"ok\" trailing")) {
            val retained = Client.capture(response(text.toByteArray()))
            check(retained.prettyText == retained.rawHeaders + text) { "Reformatted invalid JSON: $text" }
        }
    }
    test("Pretty complexity and expanded-output limits fail back to original text") {
        val deep = "[".repeat(1000) + "0" + "]".repeat(1000)
        val wide = "[" + "0,".repeat(70000) + "0]"
        for (text in listOf(deep, wide)) {
            val retained = Client.capture(response(text.toByteArray()))
            check(retained.prettyText == retained.rawHeaders + text)
        }
        val big = "[\"" + "x".repeat(Client.MAX_DISPLAY) + "\"]"
        check(Client.capture(response(big.toByteArray())).prettyText.length < Client.MAX_DISPLAY + 1024)
    }
    test("chunked gzip snapshot separates wire framing, decoded bytes and formatted JSON") {
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
        val raw = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Encoding: gzip\r\nContent-Type: application/json\r\n\r\n" +
            gzip.size.toString(16) + "\r\n" + gzip.toString(Charsets.ISO_8859_1) + "\r\n0\r\nX-Digest: yes\r\n\r\n"
        val retained = Client.capture(raw)
        check(retained.rawText == raw && retained.rawBodyBytes.toString(Charsets.ISO_8859_1).endsWith("X-Digest: yes\r\n\r\n"))
        check(retained.decodedBodyBytes!!.contentEquals(bytes) && retained.textBody == json)
        check("dechunked" in retained.prettyText && "gzip decoded" in retained.prettyText && "\n  \"ok\": true" in retained.prettyText)
        check("[Response trailers]\nX-Digest: yes" in retained.prettyText)
    }
    test("raw and zlib deflate decode are bounded and do not change the capture") {
        val deflater = java.util.zip.Deflater(6, true)
        val deflate = try {
            ByteArrayOutputStream().also { out -> java.util.zip.DeflaterOutputStream(out, deflater).use { it.write(bytes) } }.toByteArray()
        } finally { deflater.end() }
        val raw = response(deflate, encoding = "deflate")
        val retained = Client.capture(raw)
        check(retained.textBody == json && retained.rawText == raw && retained.rawBodyBytes.contentEquals(deflate))
        check("deflate decoded" in retained.prettyText)
    }
    test("only the transport's exact capped suffix is a synthetic capture notice") {
        val marker = "\n[Response capture truncated at 2 MiB]"
        val literal = Client.capture(response(("legitimate" + marker).toByteArray(), "text/plain"))
        check(!literal.truncated && literal.rawText.endsWith(marker) && literal.rawBodyBytes.toString(Charsets.UTF_8).endsWith(marker))
        val wire = response("abc".toByteArray(), "text/plain").padEnd(Client.MAX_RESPONSE, 'x')
        val retained = Client.capture(wire + marker)
        check(retained.truncated && retained.rawText == wire && retained.wireBytes.size == Client.MAX_RESPONSE)
        check(retained.prettyText.endsWith(marker) && "captured bytes retained" in retained.hexText())
        check(runCatching { Client.capture(wire + "x") }.isFailure)
    }
    test("text HTML SVG and binary classifications support smart mode selection") {
        for ((type, text) in listOf("text/plain" to "hello", "text/html" to "<h1>Hello</h1>",
            "image/svg+xml" to "<svg><text>safe</text></svg>", "application/json" to json)) {
            val retained = Client.capture(response(text.toByteArray(), type))
            check(!retained.isBinary && retained.textBody == text)
        }
        for (type in listOf("application/zip", "application/pdf", "application/protobuf", "image/png"))
            check(Client.capture(response(byteArrayOf(0, 1, -1), type)).isBinary)
        check(Client.capture(response(byteArrayOf(-1), "text/plain; charset=utf-8")).isBinary)
        check(Client.capture(response("hi".toByteArray(), encoding = "br")).decodedBodyBytes == null)
    }
    test("Hex shows wire response bytes for both text and binary with bounded preview") {
        for (payload in listOf("hello".toByteArray(), byteArrayOf(0, -1, 65))) {
            val retained = Client.capture(response(payload))
            val before = retained.wireBytes.clone()
            repeat(20) { retained.hexText(); retained.rawText; retained.prettyText }
            check(retained.wireBytes.contentEquals(before) && retained.hexText().contains("00000000"))
            check("|" in retained.hexText() && retained.rawBodyBytes.contentEquals(payload))
        }
    }
    test("bitmap sampling rejects huge dimensions and caps rounded decoded pixel count") {
        for ((width, height) in listOf(-1 to 1, 0 to 100, Int.MAX_VALUE to Int.MAX_VALUE, 32769 to 1, 32768 to 32768))
            check(responseImageSampleSize(width, height) == null)
        check(responseImageSampleSize(192, 192) == 1 && responseImageSampleSize(8192, 8192) == 8)
        check(responseImageSampleSize(2049, 1) == 2 && responseImageSampleSize(1, 2049) == 2)
        check(responseImageSampleSize(32768, 1) == 16 && responseImageSampleSize(1, 32768) == 16)
        for ((width, height) in listOf(32768 to 1, 1 to 32768, 8191 to 8193, 1001 to 2001, 192 to 192)) {
            val sample = responseImageSampleSize(width, height)!!
            check(sample > 0 && sample and (sample - 1) == 0)
            check(((width.toLong() + sample - 1) / sample) * ((height.toLong() + sample - 1) / sample) <= 1024L * 1024)
            check((width.toLong() + sample - 1) / sample <= 2048 && (height.toLong() + sample - 1) / sample <= 2048)
        }
    }
    test("PNG-backed ICO unwrap is local and original icon bytes remain intact") {
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/l1sAAAAASUVORK5CYII=")
        val ico = ByteArray(22 + png.size)
        val buf = java.nio.ByteBuffer.wrap(ico).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.putShort(2, 1); buf.putShort(4, 1); ico[6] = 1; ico[7] = 1
        buf.putInt(14, png.size); buf.putInt(18, 22); System.arraycopy(png, 0, ico, 22, png.size)
        val retained = Client.capture(response(ico, "image/x-icon"))
        check(retained.imageBytes()!!.contentEquals(png) && retained.rawBodyBytes.contentEquals(ico))
        check(Client.capture(response(png, "application/octet-stream")).imageBytes()!!.contentEquals(png))
    }
    test("uncompressed ICO DIB gets a bounded native BMP wrapper") {
        val ico = ByteArray(22 + 48)
        val buf = java.nio.ByteBuffer.wrap(ico).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.putShort(2, 1); buf.putShort(4, 1); ico[6] = 1; ico[7] = 1
        buf.putInt(14, 48); buf.putInt(18, 22); buf.putInt(22, 40); buf.putInt(26, 1); buf.putInt(30, 2)
        buf.putShort(34, 1); buf.putShort(36, 32); buf.putInt(42, 4)
        val bmp = Client.capture(response(ico, "image/x-icon")).imageBytes()!!
        check(bmp[0] == 66.toByte() && bmp[1] == 77.toByte() && bmp.size == 58)
        val result = java.nio.ByteBuffer.wrap(bmp).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        check(result.getInt(22) == 1 && result.getInt(34) == 4)
    }
    test("malformed icon offsets and directory sizes never overflow or allocate huge output") {
        for (count in listOf(0, 1, 256, 65535)) {
            val ico = ByteArray(70)
            val buf = java.nio.ByteBuffer.wrap(ico).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            buf.putShort(2, 1); buf.putShort(4, count.toShort()); buf.putInt(14, Int.MAX_VALUE); buf.putInt(18, Int.MAX_VALUE)
            check(Client.capture(response(ico, "image/x-icon")).imageBytes()!!.contentEquals(ico))
        }
    }
    test("static native HTML input drops scripts, embeds and image tags without regex backtracking") {
        val html = "<h1>Hello</h1><SCRIPT src='https://invalid.test/a'>secret()</SCRIPT>" +
            "<style>body{color:red}</style><iframe src='https://invalid.test/'>hidden</iframe>" +
            "<img src='https://invalid.test/image'><embed src='file:///private'><object>hidden</object><p>Safe</p>"
        check(Client.staticHtml(html) == "<h1>Hello</h1><p>Safe</p>")
        check(Client.staticHtml("before<script>" + "<script>".repeat(20000)) == "before")
        check(Client.staticHtml("plain text") == "plain text")
        check(Client.staticHtml("<svg><text>inert text</text></svg>").contains("inert text"))
        check(runCatching { Client.staticHtml("x".repeat(Client.MAX_DISPLAY + 1)) }.isFailure)
    }
    test("manual header-only requests accept LF CRLF and one trailing newline without requiring a blank line") {
        for (eol in listOf("\n", "\r\n")) for (suffix in listOf("", eol)) {
            val text = "GET https://example.test/path HTTP/1.1" + eol + "Host: example.test" + eol + "X-Test: yes" + suffix
            val normalized = Editor.normalizeHeaderOnlyRequest(text)
            check(normalized == "GET https://example.test/path HTTP/1.1\r\nHost: example.test\r\nX-Test: yes\r\n\r\n")
            check(Editor.normalizeHeaderOnlyRequest(normalized) == normalized)
            check(Editor.request(text) == normalized)
        }
    }
    test("manual origin-form requests keep explicit scheme host case and port checks") {
        val text = "GET /api?q=one HTTP/1.1\nhOsT: example.test:8080\nX-Test: value"
        val wire = Editor.request(text, repeaterScheme = "http")
        check(wire.startsWith("GET http://example.test:8080/api?q=one HTTP/1.1\r\n") && wire.endsWith("\r\n\r\n"))
        val ipv6 = Editor.request("GET http://[::1]:8080/a HTTP/1.1\nHost: [::1]:8080")
        check(ipv6.startsWith("GET http://[::1]:8080/a HTTP/1.1\r\n"))
        reject("GET https://example.test/ HTTP/1.1\nHost: other.test")
        reject("GET / HTTP/1.1\nHost: example.test:0")
    }
    test("unseparated bodies malformed headers and missing declared bodies remain rejected") {
        val head = "GET https://example.test/ HTTP/1.1\nHost: example.test"
        for (tail in listOf("\nbody text", "\n{\"ok\":true}", "\nname=value", "\nBad Header: value", "\nBad", "\n folded: value",
            "\nX-Test: bad\u0001", "\nX-Test: bad\rvalue", "\nContent-Length: 3", "\nContent-Length: -1",
            "\nContent-Length: abc", "\nTransfer-Encoding: chunked", "\nHost: example.test")) reject(head + tail)
        reject("NOT A REQUEST\nHost: example.test")
        reject("GET https://example.test/ HTTP/1.1\nX-Test: no-host")
        val zero = Editor.request(head + "\nContent-Length: 0")
        check(zero.endsWith("Content-Length: 0\r\n\r\n") && body(zero).isEmpty())
    }
    test("already separated requests preserve literal body bytes and cURL import remains intact") {
        val text = "POST https://example.test/ HTTP/1.1\r\nHost: example.test\r\nContent-Length: 4\r\n\r\na\r\nb"
        check(Editor.normalizeHeaderOnlyRequest(text) == text && Editor.request(text) == text)
        check(body(Editor.request("curl https://example.test --data-raw 'literal'")) == "literal")
        val complete = "GET https://example.test/ HTTP/1.1\nHost: example.test\n\n"
        check(Editor.normalizeHeaderOnlyRequest(complete) == complete && Editor.request(complete).endsWith("\r\n\r\n"))
    }
    test("interception and response canonicalization still require explicit separators") {
        val original = "GET https://example.test/ HTTP/1.1\r\nHost: example.test\r\n\r\n"
        check(runCatching { Editor.request(original.removeSuffix("\r\n\r\n"), original) }.isFailure)
        check(runCatching { Editor.response("HTTP/1.1 200 OK\nContent-Length: 0") }.isFailure)
        check(Editor.request(original, original) == original)
    }
    test("manual normalization does not bypass header line count byte or framing limits") {
        val head = "GET https://example.test/ HTTP/1.1\nHost: example.test"
        reject(head + "\nX-Test: " + "a".repeat(32768))
        reject(head + "\nX-Test: " + "a".repeat(1024 * 1024))
        reject(head + "\nX-Test: \u0000")
        reject(head + "\nX-Test: 🙂")
        reject(head + "\nContent-Length: 0\nContent-Length: 0")
        reject(head + (0..101).joinToString("") { "\nX-$it: a" })
    }
    test("manual no-blank-line request sends canonical header-only bytes to a loopback target") {
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val received = java.util.concurrent.atomic.AtomicReference<String>()
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
            val worker = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = socket.getInputStream(); val captured = ByteArrayOutputStream()
                        while (!captured.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
                            val byte = input.read(); check(byte >= 0 && captured.size() < 32768); captured.write(byte)
                        }
                        received.set(captured.toString("ISO-8859-1"))
                        socket.getOutputStream().apply { write("HTTP/1.1 204 No Content\r\n\r\n".toByteArray()); flush() }
                    }
                } catch (problem: Throwable) { failure.set(problem) }
            }.apply { isDaemon = true; start() }
            val result = Client.send(Editor.request("GET http://127.0.0.1:${server.localPort}/manual HTTP/1.1\nHost: 127.0.0.1:${server.localPort}"))
            worker.join(6000)
            check(!worker.isAlive && failure.get() == null && result.startsWith("HTTP/1.1 204"))
            check(received.get() == "GET /manual HTTP/1.1\r\nHost: 127.0.0.1:${server.localPort}\r\nConnection: close\r\n\r\n")
        }
    }
    test("response-only highlight prefix is at most 16 KiB and never splits a surrogate") {
        check(responseSpanEnd("") == 0 && responseSpanEnd("short") == 5)
        val value = "x".repeat(16 * 1024 - 1) + "😀tail"
        val end = responseSpanEnd(value)
        check(end == 16 * 1024 - 1 && !value[end - 1].isHighSurrogate())
        check(responseSpanEnd("x".repeat(Client.MAX_RESPONSE)) == 16 * 1024)
    }
    test("compact Hex shows an entire 64 KiB page below the 256 Ki character ceiling") {
        val data = ByteArray(64 * 1024) { (it % 256).toByte() }
        val before = data.clone()
        val hex = dev.t4xsuite.proxy.WorkbenchTools.chunkHex(data, 65536)
        check(hex.startsWith("00010000") && "0001ffe0" in hex)
        check(hex.length <= 262144 && data.contentEquals(before))
        check("00FF41" in dev.t4xsuite.proxy.WorkbenchTools.chunkHex(byteArrayOf(0, -1, 65)))
        check(dev.t4xsuite.proxy.WorkbenchTools.chunkHex(byteArrayOf()).isEmpty())
    }
    test("image candidate magic accepts native bitmap formats without parsing ordinary text") {
        val candidates = listOf(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10), byteArrayOf(-1, -40, -1),
            "GIF87a".toByteArray(), "GIF89a".toByteArray(), "BM".toByteArray(), byteArrayOf(0, 0, 1, 0),
            byteArrayOf(82, 73, 70, 70, 0, 0, 0, 0, 87, 69, 66, 80))
        candidates.forEach { check(responseHasImageMagic(it)) }
        for (bytes in listOf(byteArrayOf(), byteArrayOf(-119, 80), "<html>safe</html>".toByteArray(), "{\"ok\":true}".toByteArray(),
            "RIFF1234WAVE".toByteArray(), "%PDF-test".toByteArray())) check(!responseHasImageMagic(bytes))
    }
    println("$passed Repeater upgrade behavioral groups passed.")
}


// @production RepeaterBehaviorTests_1
