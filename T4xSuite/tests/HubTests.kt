package dev.t4xsuite.contracts.hub

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.t4xsuite.hub.*
import java.io.File
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream

private fun base(type: String = "tool"): JsonObject = JsonObject().apply {
    addProperty("schema", HubLimits.SCHEMA); addProperty("id", "fixture-module")
    addProperty("type", type); addProperty("name", "Fixture module")
    addProperty("version", "1.0.0"); addProperty("description", "Authorized synthetic fixture.")
}
private fun strings(vararg values: String) = JsonArray().apply { values.forEach { add(it) } }
private fun probeJson() = base().apply {
    addProperty("engine", "http_probe"); add("paths", strings("/admin", "/health"))
}
private fun payloadJson() = base("payload").apply {
    addProperty("category", "Fixtures"); add("payloads", strings("' OR 1=1 -- ", "fixture-b"))
}
private fun wikiJson() = base("wiki").apply { addProperty("content_md", "# Fixture\n\nUse approved test accounts.") }
private fun ruleJson(pattern: String, group: Int = 0) = JsonObject().apply {
    addProperty("label", "Fixture"); addProperty("pattern", pattern); addProperty("group", group)
}
private fun regexJson(pattern: String = "/api/([a-z]+)", group: Int = 1) = base().apply {
    addProperty("engine", "regex_extract"); add("regex_rules", JsonArray().apply { add(ruleJson(pattern, group)) })
}
private fun catalog(version: String = "1.1.0", type: String = "tool") = JsonArray().apply {
    add(base(type).apply { remove("schema"); addProperty("version", version); addProperty("path", "tools/fixture-module.t4x") })
}.toString()
private fun parse(obj: JsonObject) = HubEngine.parseModule(obj.toString(), false)
private fun rejects(block: () -> Unit) { check(runCatching(block).isFailure) { "Unsafe/invalid Hub input accepted" } }
private fun orderingModule(section: HubSection, id: String, name: String, builtIn: Boolean = false, version: String = "1.0.0"): HubModule {
    val json = when (section) { HubSection.TOOLS -> probeJson(); HubSection.PAYLOADS -> payloadJson(); HubSection.WIKI -> wikiJson() }
    json.addProperty("id", id); json.addProperty("name", name); json.addProperty("version", version)
    return HubEngine.parseModule(json.toString(), builtIn)
}

/** Each fixture reports worker assertions and always stops its server/executor. */
private class Fixture(handler: (HttpExchange) -> Unit) : AutoCloseable {
    private val failure = AtomicReference<Throwable?>()
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "hub-loopback-fixture").apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        this.executor = this@Fixture.executor
        createContext("/") { exchange ->
            try { handler(exchange) } catch (error: Throwable) { failure.compareAndSet(null, error) }
            finally { exchange.close() }
        }
        start()
    }
    val url = "http://127.0.0.1:${server.address.port}"
    override fun close() { server.stop(0); executor.shutdownNow(); failure.get()?.let { throw AssertionError("Hub fixture failed", it) } }
}
private fun HttpExchange.respond(status: Int, body: String = "") {
    if (status == 304 || requestMethod == "HEAD") { sendResponseHeaders(status, -1); return }
    val bytes = body.toByteArray(Charsets.UTF_8)
    sendResponseHeaders(status, bytes.size.toLong()); responseBody.write(bytes)
}

/** Lazy multi-megabyte producer, with no prebuilt raw JSON document. */
private class ChunkStream(private val chunks: Iterator<String>) : InputStream() {
    private var bytes = ByteArray(0); private var offset = 0
    var bytesRead = 0L
        private set
    private fun availableChunk(): Boolean {
        while (offset == bytes.size && chunks.hasNext()) { bytes = chunks.next().toByteArray(Charsets.UTF_8); offset = 0 }
        return offset < bytes.size
    }
    override fun read(): Int {
        if (!availableChunk()) return -1
        bytesRead++; return bytes[offset++].toInt() and 255
    }
    override fun read(destination: ByteArray, start: Int, length: Int): Int {
        if (length == 0) return 0
        if (!availableChunk()) return -1
        val count = minOf(length, bytes.size - offset)
        bytes.copyInto(destination, start, offset, offset + count); offset += count; bytesRead += count
        return count
    }
}

/** Compiles to HubTestsKt; invoked by the shared runner, with no Android API/fakes. */
fun runTests() {
    var passed = 0
    fun test(name: String, block: () -> Unit) { block(); passed++; println("PASS Hub: $name") }

    test("tool, payload and wiki wire models and immutable parsed collections") {
        val tool = parse(probeJson())
        check(tool.id == "fixture-module" && tool.engine == ToolEngine.HTTP_PROBE && tool.author == "Community")
        check(tool.section == HubSection.TOOLS && !tool.builtIn && tool.method == "GET" && 403 in tool.matchStatuses)
        check(HubEngine.parseModule(probeJson().toString(), true).builtIn)
        val payload = parse(payloadJson()); check(payload.payloads.first().endsWith("-- ") && payload.section == HubSection.PAYLOADS)
        check(parse(wikiJson()).contentMd.startsWith("# Fixture"))
        rejects { (tool.paths as MutableList).add("/mutated") }
        rejects { (tool.matchStatuses as MutableSet).add(999) }
        check(HubSection.values().map { it.wire to it.label } == listOf("tool" to "Tools", "payload" to "Payloads", "wiki" to "Wiki"))
    }
    test("all Hub tabs keep canonical built-ins first including newer private overrides") {
        for (section in HubSection.values()) {
            val bundled = listOf(orderingModule(section, "builtin-z", "Zulu bundled", true),
                orderingModule(section, "builtin-a", "Alpha bundled", true))
            val user = orderingModule(section, "user-module", "AAA user")
            val override = bundled.first().copy(name = "Renamed override", version = "2.0.0", builtIn = false)
            val orders = mapOf(user.id to 1L, override.id to 99L)
            for (installed in listOf(listOf(user), listOf(user, override), listOf(override, user))) {
                val merged = HubEngine.mergeModules(bundled, installed, orders)
                check(merged.map { it.id } == listOf("builtin-z", "builtin-a", "user-module")) { section }
                if (override in installed) check(merged.first() == override && !merged.first().builtIn)
                check(HubEngine.filterModules(merged, section, "fixture").map { it.id } == merged.map { it.id })
            }
            val oldOverride = override.copy(version = "0.9.0")
            check(HubEngine.mergeModules(bundled, listOf(oldOverride), orders) == bundled)
            rejects { HubEngine.mergeModules(bundled, listOf(override.copy(section = HubSection.values()[(section.ordinal + 1) % 3])), orders) }
        }
    }
    test("import A then B appends in chronological order in Tools Payloads and Wiki") {
        val bundled = HubSection.values().map { orderingModule(it, "builtin-${it.wire}", "Zulu built-in", true) }
        var orders = emptyMap<String, Long>()
        val installed = ArrayList<HubModule>()
        for (section in HubSection.values()) {
            val a = orderingModule(section, "z-first-${section.wire}", "Zulu A")
            val b = orderingModule(section, "a-second-${section.wire}", "Alpha B")
            for (module in listOf(a, b)) {
                orders = HubEngine.recordModuleInstall(orders, installed.map { it.id }.toSet(), module.id)
                installed += module
                // Recreate metadata as on restart; neither filesystem enumeration nor display names define order.
                orders = HubEngine.parseModuleInstallOrder(HubEngine.serializeModuleInstallOrder(orders))
                val visible = HubEngine.filterModules(HubEngine.mergeModules(bundled, installed.reversed(), orders), section, "")
                check(visible.map { it.id } == listOf("builtin-${section.wire}", a.id) + if (module == b) listOf(b.id) else emptyList<String>())
            }
        }
        for (section in HubSection.values()) {
            val merged = HubEngine.mergeModules(bundled, installed, orders)
            check(HubEngine.filterModules(merged, section, "FIXTURE").map { it.id } ==
                listOf("builtin-${section.wire}", "z-first-${section.wire}", "a-second-${section.wire}"))
            check(HubEngine.filterModules(merged, section, "  authorized  ").map { it.id } ==
                HubEngine.filterModules(merged, section, "").map { it.id })
        }
    }
    test("updating A preserves its original order before B after metadata reload in all tabs") {
        for (section in HubSection.values()) {
            val bundled = listOf(orderingModule(section, "builtin-module", "Built-in", true))
            val a = orderingModule(section, "module-a", "Zulu A")
            val b = orderingModule(section, "module-b", "Alpha B")
            var orders = HubEngine.recordModuleInstall(emptyMap(), emptySet(), a.id)
            orders = HubEngine.recordModuleInstall(orders, setOf(a.id), b.id)
            val original = orders.getValue(a.id)
            val updated = a.copy(version = "2.0.0", name = "AAA updated A")
            orders = HubEngine.recordModuleInstall(orders, setOf(a.id, b.id), updated.id)
            check(orders.getValue(a.id) == original && orders.getValue(b.id) > original)
            orders = HubEngine.parseModuleInstallOrder(HubEngine.serializeModuleInstallOrder(orders))
            val merged = HubEngine.mergeModules(bundled, listOf(b, updated), orders)
            check(merged.map { it.id } == listOf("builtin-module", a.id, b.id))
            check(merged[1] == updated)
            check(HubEngine.filterModules(merged, section, "updated") == listOf(updated))
        }
    }
    test("legacy missing orders and equal orders use deterministic IDs before new installs") {
        for (section in HubSection.values()) {
            val a = orderingModule(section, "legacy-a", "Zulu legacy")
            val b = orderingModule(section, "legacy-b", "Alpha legacy")
            val fresh = orderingModule(section, "aaa-new", "AAA new")
            for (input in listOf(listOf(b, a), listOf(a, b))) {
                check(HubEngine.mergeModules(emptyList(), input, emptyMap()).map { it.id } == listOf(a.id, b.id))
                check(HubEngine.mergeModules(emptyList(), input, mapOf(a.id to 7L, b.id to 7L)).map { it.id } == listOf(a.id, b.id))
            }
            val orders = HubEngine.recordModuleInstall(emptyMap(), setOf(a.id, b.id), fresh.id)
            val legacyUpdate = HubEngine.recordModuleInstall(orders, setOf(a.id, b.id, fresh.id), a.id)
            check(legacyUpdate.getValue(a.id) == 0L && legacyUpdate.getValue(b.id) == 0L)
            check(HubEngine.mergeModules(emptyList(), listOf(fresh, b, a.copy(version = "2.0.0")), legacyUpdate).map { it.id } == listOf(a.id, b.id, fresh.id))
        }
    }
    test("install metadata is strict bounded immutable and prunes deleted or failed reservations") {
        val orders = HubEngine.recordModuleInstall(mapOf("module-a" to 10L, "deleted-module" to 99L), setOf("module-a"), "module-b")
        check(orders == mapOf("module-a" to 10L, "module-b" to 11L))
        val retry = HubEngine.recordModuleInstall(orders, setOf("module-a"), "module-c")
        check(retry == mapOf("module-a" to 10L, "module-c" to 11L))
        val reinstall = HubEngine.recordModuleInstall(orders, setOf("module-b"), "module-a")
        check(reinstall.getValue("module-a") > reinstall.getValue("module-b"))
        val parsed = HubEngine.parseModuleInstallOrder(HubEngine.serializeModuleInstallOrder(orders))
        check(parsed == orders)
        rejects { (parsed as MutableMap)["module-a"] = 99L }
        rejects { (orders as MutableMap)["module-a"] = 99L }
        for (json in listOf("[]", "{\"../escape\":1}", "{\"module-a\":-1}", "{\"module-a\":1.5}",
            "{\"module-a\":\"1\"}", "{\"module-a\":null}", "{\"module-a\":9223372036854775808}",
            "{\"module-a\":1,\"module-a\":2}", "{}{}", " ".repeat(HubLimits.MAX_INSTALL_ORDER_BYTES + 1))) {
            rejects { HubEngine.parseModuleInstallOrder(json) }
        }
        rejects { HubEngine.serializeModuleInstallOrder(mapOf("module-a" to -1L)) }
        rejects { HubEngine.recordModuleInstall(mapOf("module-a" to Long.MAX_VALUE), setOf("module-a"), "module-b") }
    }
    test("strict schema, JSON types, unknown/duplicate keys, trailing data and depth") {
        for ((key, value) in listOf("schema" to "v2", "type" to "unknown", "id" to "../oops", "id" to "..", "id" to "a",
            "id" to "UPPER", "name" to " ", "version" to "v1.0", "version" to "1..0", "author" to "", "description" to "")) {
            rejects { parse(probeJson().apply { addProperty(key, value) }) }
        }
        rejects { parse(probeJson().apply { addProperty("builtIn", true) }) }
        rejects { parse(probeJson().apply { addProperty("id", 12) }) }
        rejects { parse(probeJson().apply { add("icon_svg", null) }) }
        rejects { parse(probeJson().apply { remove("name") }) }
        val json = probeJson().toString()
        for (raw in listOf(json + "{}", json.dropLast(1) + ",\"name\":\"again\"}", json.replace("\"schema\"", "schema"),
            json.dropLast(1) + ",}", "/*comment*/$json", json.replace("\"paths\":", "\"extra\":"))) rejects { HubEngine.parseModule(raw, false) }
        rejects { HubEngine.parseModule("{\"deep\":" + "[".repeat(26) + "0" + "]".repeat(26) + "}", false) }
        rejects { parse(probeJson().apply { addProperty("name", "n".repeat(81)) }) }
        rejects { parse(probeJson().apply { addProperty("author", "a".repeat(65)) }) }
        rejects { parse(probeJson().apply { addProperty("description", "d".repeat(181)) }) }
    }
    test("raw UTF-8, HTML, Markdown, payload count and item size limits") {
        rejects { HubEngine.parseModule(" ".repeat(HubLimits.MAX_MODULE_BYTES + 1), false) }
        rejects { HubEngine.parseModule("é".repeat(HubLimits.MAX_MODULE_BYTES / 2 + 1), false) }
        val html = base().apply { addProperty("engine", "html_app"); addProperty("html_content", "x".repeat(HubLimits.MAX_HTML_BYTES)) }
        check(parse(html).htmlContent!!.length == HubLimits.MAX_HTML_BYTES)
        rejects { parse(html.apply { addProperty("html_content", "x".repeat(HubLimits.MAX_HTML_BYTES + 1)) }) }
        rejects { parse(html.apply { addProperty("html_content", "é".repeat(HubLimits.MAX_HTML_BYTES / 2 + 1)) }) }
        check(parse(wikiJson().apply { addProperty("content_md", "x".repeat(HubLimits.MAX_WIKI_BYTES)) }).contentMd.length == HubLimits.MAX_WIKI_BYTES)
        rejects { parse(wikiJson().apply { addProperty("content_md", "x".repeat(HubLimits.MAX_WIKI_BYTES + 1)) }) }
        val items = JsonArray().apply { repeat(2000) { add("fixture-$it") } }
        check(parse(payloadJson().apply { add("payloads", items) }).payloads.size == 2000)
        rejects { parse(payloadJson().apply { add("payloads", items.deepCopy().apply { add("one-more") }) }) }
        check(parse(payloadJson().apply { add("payloads", strings("x".repeat(4096))) }).payloads.single().length == 4096)
        rejects { parse(payloadJson().apply { add("payloads", strings("x".repeat(4097))) }) }
        rejects { parse(payloadJson().apply { add("payloads", strings("")) }) }
    }
    test("HTTP config rejects foreign paths, invalid statuses, methods and engine crossover") {
        for (path in listOf("//other.test/a", "https://other.test/", "/x#fragment", "/x\r\nHeader:x", "/\\other", "relative"))
            rejects { parse(probeJson().apply { add("paths", strings(path)) }) }
        check(parse(probeJson().apply { addProperty("method", "HEAD") }).method == "HEAD")
        rejects { parse(probeJson().apply { addProperty("method", "POST") }) }
        rejects { parse(probeJson().apply { add("paths", JsonArray()) }) }
        val paths = JsonArray().apply { repeat(500) { add("/p$it") } }
        check(parse(probeJson().apply { add("paths", paths) }).paths.size == 500)
        rejects { parse(probeJson().apply { add("paths", paths.deepCopy().apply { add("/extra") }) }) }
        for (status in listOf(99, 600, 9999)) rejects {
            parse(probeJson().apply { add("match_statuses", JsonArray().apply { add(status) }) })
        }
        rejects { parse(probeJson().apply { add("match_statuses", strings("200")) }) }
        rejects { parse(probeJson().apply { addProperty("html_content", "<html>bad crossover</html>") }) }
    }
    test("safe basic SVG paths/circles/rects and script, event, URL, entity rejection") {
        val svg = "<svg viewBox=\"0 0 24 24\"><path d=\"M2 2h20v20H2z\"/><circle cx=\"12\" cy=\"12\" r=\"3\"/><rect x=\"4\" y=\"4\" width=\"2\" height=\"2\"/></svg>"
        check(parse(probeJson().apply { addProperty("icon_svg", svg) }).iconSvg == svg)
        for (unsafe in listOf(
            svg.replace("</svg>", "<script>alert(1)</script></svg>"), svg.replace("<svg ", "<svg onload=\"alert(1)\" "),
            svg.replace("<svg ", "<svg onerror=\"x\" "), svg.replace("<svg ", "<svg onfocus=\"x\" "),
            svg.replace("<svg ", "<svg href=\"javascript:alert(1)\" "), svg.replace("<svg ", "<svg href=\"https://x.test/\" "),
            svg.replace("<svg ", "<svg href=\"http://x.test/\" "), "<!DOCTYPE svg [<!ENTITY x SYSTEM 'file:///etc/passwd'>]>$svg",
            svg.replace("M2 2h20v20H2z", "M2 2L"), svg.replace("M2 2h20v20H2z", "M0 0A4 4 0 0 0 1 1"),
            svg.replace("r=\"3\"", "r=\"NaN\""), svg.replace("24 24", "24 12"), svg.replace("</svg>", "&evil;</svg>"),
            svg.replace("</svg>", "<foreignObject/></svg>"), "<svg>" + " ".repeat(16384) + "</svg>")) {
            rejects { parse(probeJson().apply { addProperty("icon_svg", unsafe) }) }
        }
    }
    test("canonical Base64 validation and encoded size cap") {
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a9WQAAAAASUVORK5CYII="
        check(parse(probeJson().apply { addProperty("icon_base64", png) }).iconBase64 == png)
        for (value in listOf("%%%", "data:image/png;base64,$png", "YQ", "YQ=", "YR==", " ", "A".repeat(32772)))
            rejects { parse(probeJson().apply { addProperty("icon_base64", value) }) }
    }
    test("numeric dotted and SemVer comparison, update matching and catalog safety") {
        for ((a, b) in listOf("1.10.0" to "1.2.0", "2" to "1.99.99", "1.0.0" to "1.0.0-rc.9",
            "1.0.0-rc.10" to "1.0.0-rc.2", "1.0.0-beta" to "1.0.0-1", "999999999999999999999" to "2")) {
            check(HubEngine.compareVersions(a, b) > 0); check(HubEngine.compareVersions(b, a) < 0)
        }
        check(HubEngine.compareVersions("1.0", "1.0.0") == 0)
        check(HubEngine.compareVersions("1.0.0+abc", "1.0.0+xyz") == 0)
        rejects { HubEngine.compareVersions("1.01.0", "1.0") }
        rejects { HubEngine.compareVersions("1.0-01", "1.0") }
        val installed = listOf(parse(probeJson()))
        val updates = HubEngine.findAvailableUpdates(installed, HubEngine.parseStoreIndex(catalog()))
        check(updates.keys == setOf("fixture-module") && updates.getValue("fixture-module").version == "1.1.0")
        check(HubEngine.findAvailableUpdates(installed, HubEngine.parseStoreIndex(catalog("0.9"))).isEmpty())
        check(HubEngine.findAvailableUpdates(installed, HubEngine.parseStoreIndex(catalog("1.0.0"))).isEmpty())
        check(HubEngine.findAvailableUpdates(installed, HubEngine.parseStoreIndex(catalog("2.0", "wiki"))).isEmpty())
        check(HubEngine.parseStoreIndex("[]").isEmpty())
        check(HubEngine.parseStoreIndex("{\"modules\":[]}").isEmpty())
        val catalogArray = HubEngine.parseJson(catalog(), HubLimits.MAX_INDEX_BYTES).asJsonArray
        val bareEntry = catalogArray[0].asJsonObject
        check(HubEngine.parseStoreIndex(bareEntry.toString()).single().id == "fixture-module")
        check(HubEngine.parseStoreIndex(catalog()).single().path == "tools/fixture-module.t4x")
        val safeSvg = "<svg viewBox=\"0 0 24 24\"><circle cx=\"12\" cy=\"12\" r=\"4\"/></svg>"
        val iconEntry = bareEntry.deepCopy().apply { addProperty("icon_svg", safeSvg) }
        check(HubEngine.parseStoreIndex("{\"modules\":[${iconEntry}]}").single().iconSvg == safeSvg)
        rejects { HubEngine.parseStoreIndex(bareEntry.deepCopy().apply { remove("path") }.toString()) }
        rejects { HubEngine.parseStoreIndex(bareEntry.deepCopy().apply { remove("name") }.toString()) }
        rejects { HubEngine.parseStoreIndex(bareEntry.deepCopy().apply { addProperty("path", "tools/../escape.t4x") }.toString()) }
        for (path in listOf("../escape.t4x", "https://other.test/a.t4x", "/a.t4x", "tools/%2e%2e/a.t4x", "tools//a.t4x", "tools/a.t4x?x"))
            rejects { HubEngine.parseStoreIndex(catalog().replace("tools/fixture-module.t4x", path)) }
        rejects { HubEngine.parseStoreIndex(JsonArray().apply { add(bareEntry); add(bareEntry) }.toString()) }
    }
    test("ETag 200/304 round trip, direct transport, user agent and response size bounds") {
        val requests = AtomicInteger(); val proxySelections = AtomicInteger()
        val previous = ProxySelector.getDefault()
        try {
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> { proxySelections.incrementAndGet(); error("Hub must connect directly") }
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) { error("Unexpected proxy") }
            })
            Fixture { exchange ->
                check(exchange.requestURI.path == "/store/index.json")
                check(exchange.requestHeaders.getFirst("User-Agent") == "T4xSuite-Android/1.6.0")
                when (requests.getAndIncrement()) {
                    0 -> { check(exchange.requestHeaders.getFirst("If-None-Match") == null); exchange.responseHeaders.add("ETag", "\"one\""); exchange.respond(200, catalog()) }
                    1 -> { check(exchange.requestHeaders.getFirst("If-None-Match") == "\"one\""); exchange.respond(304) }
                    else -> { check(exchange.requestHeaders.getFirst("If-None-Match") == "\"one\""); exchange.responseHeaders.add("ETag", "W/\"two\""); exchange.respond(304) }
                }
            }.use { fixture ->
                val fresh = HubEngine.fetchStoreIndex(fixture.url + "/store/")
                check(!fresh.notModified && fresh.etag == "\"one\"" && fresh.indexJson != null)
                val cachedIndex = fresh.indexJson!!
                val same = HubEngine.fetchStoreIndex(fixture.url + "/store", fresh.etag)
                check(same.notModified && same.etag == fresh.etag && same.indexJson == null)
                check(HubEngine.findAvailableUpdates(listOf(parse(probeJson())), HubEngine.parseStoreIndex(cachedIndex)).size == 1)
                val replaced = HubEngine.fetchStoreIndex(fixture.url + "/store", same.etag)
                check(replaced.etag == "W/\"two\"" && replaced.notModified)
            }
            check(requests.get() == 3 && proxySelections.get() == 0)
        } finally { ProxySelector.setDefault(previous) }
        Fixture { it.sendResponseHeaders(200, HubLimits.MAX_INDEX_BYTES.toLong() + 1) }.use { fixture -> rejects { HubEngine.fetchStoreIndex(fixture.url) } }
        Fixture { exchange ->
            exchange.sendResponseHeaders(200, 0) // Chunked: enforce the actual stream cap, not only Content-Length.
            try {
                exchange.responseBody.write("[]".toByteArray())
                val padding = ByteArray(8192) { 32 }
                repeat(65) { exchange.responseBody.write(padding) }
            } catch (_: java.io.IOException) { /* Expected client disconnect on oversized input. */ }
        }.use { fixture -> rejects { HubEngine.fetchStoreIndex(fixture.url) } }
        Fixture { it.responseHeaders.add("Location", "/different"); it.respond(302, "redirect") }.use { fixture -> rejects { HubEngine.fetchStoreIndex(fixture.url) } }
        Fixture { it.respond(503, "temporarily unavailable") }.use { fixture ->
            val error = runCatching { HubEngine.fetchStoreIndex(fixture.url) }.exceptionOrNull()
            check(error is StoreHttpException && error.statusCode == 503)
        }
        Fixture { it.respond(200, "{\"modules\":[{\"id\":\"bad\"}]}") }.use { fixture ->
            val error = runCatching { HubEngine.fetchStoreIndex(fixture.url) }.exceptionOrNull()
            check(error is StoreCatalogFormatException && error.safeDetail == "Missing type")
        }
        rejects { HubEngine.fetchStoreIndex("file:///tmp/store") }
        rejects { HubEngine.fetchStoreIndex("http://127.0.0.1", "bad\r\nHeader: x") }
    }
    test("all catalog root forms share strict fields, icons, traversal and UTF-8 size bounds") {
        val entry = HubEngine.parseJson(catalog(), HubLimits.MAX_INDEX_BYTES).asJsonArray[0].asJsonObject
        val svg = "<svg viewBox=\"0 0 24 24\"><rect x=\"4\" y=\"4\" width=\"16\" height=\"16\"/></svg>"
        val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a9WQAAAAASUVORK5CYII="
        val forms: List<(JsonObject) -> String> = listOf({ it.toString() }, { "[$it]" }, { "{\"modules\":[$it]}" })
        for (form in forms) {
            val parsed = HubEngine.parseStoreIndex(form(entry.deepCopy().apply {
                addProperty("icon_svg", svg); addProperty("icon_base64", png)
            })).single()
            check(parsed.iconSvg == svg && parsed.iconBase64 == png && parsed.author == "Community")
            for (field in listOf("id", "path", "type", "name", "version", "description")) {
                rejects { HubEngine.parseStoreIndex(form(entry.deepCopy().apply { remove(field) })) }
            }
            for ((field, value) in listOf("path" to "tools/../escape.t4x", "path" to "tools/%2e%2e/escape.t4x",
                "icon_svg" to "<svg onload=\"x\"/>", "icon_base64" to "YR==", "unknown" to "value")) {
                rejects { HubEngine.parseStoreIndex(form(entry.deepCopy().apply { addProperty(field, value) })) }
            }
            val document = form(entry)
            check(HubEngine.parseStoreIndex(document + " ".repeat(HubLimits.MAX_INDEX_BYTES - document.length)).size == 1)
            rejects { HubEngine.parseStoreIndex(document + "é".repeat(HubLimits.MAX_INDEX_BYTES / 2)) }
            rejects { (HubEngine.parseStoreIndex(document) as MutableList).clear() }
        }
        rejects { HubEngine.parseStoreIndex(entry.deepCopy().apply { add("modules", JsonArray()) }.toString()) }
        for (invalid in listOf("null", "true", "42", "{}", "{\"modules\":{}}")) rejects { HubEngine.parseStoreIndex(invalid) }
    }
    test("catalog diagnostics never disclose remote parser values and transport failures retain their category") {
        for (message in listOf("malformed at $.secret-token", "https://example.test/private\nsecret", "\u202Espoof")) {
            check(StoreCatalogFormatException(message).safeDetail == "Invalid JSON, metadata, path or icon")
        }
        check(StoreCatalogFormatException("Missing path").safeDetail == "Missing path")
        Fixture { it.respond(200, "[broken JSON]") }.use { fixture ->
            check(runCatching { HubEngine.fetchStoreIndex(fixture.url) }.exceptionOrNull() is StoreCatalogFormatException)
        }
        val closedUrl = Fixture { it.respond(200, "[]") }.use { it.url }
        check(runCatching { HubEngine.fetchStoreIndex(closedUrl) }.exceptionOrNull() is StoreNetworkException)
    }
    test("streaming CRT JSON, JSONL and DNS lines deduplicate, normalize and sort") {
        val json = "[{\"name_value\":\"*.Z.example.com\\napi.example.com\\nAPI.example.com.\",\"ignored\":\"not-a-result.test\"}," +
            "{\"dns_names\":[\"a.example.com\",\"*.api.example.com\",\"bad name\",\"-bad.example.com\"]}," +
            "{\"nested\":{\"name_value\":\"b.example.com\"}}]"
        check(HubEngine.parseCrtNameResponse(json.byteInputStream()) == listOf("a.example.com", "api.example.com", "b.example.com", "z.example.com"))
        val lines = "*.B.example.com\r\na.example.com\nA.example.com\n".byteInputStream()
        check(HubEngine.parseCrtNameResponse(lines) == listOf("a.example.com", "b.example.com"))
        check(HubEngine.parseCrtNameResponse("{\"name_value\":\"b.example.com\"}\n{\"name_value\":\"a.example.com\"}".byteInputStream()).size == 2)
        rejects { HubEngine.parseCrtNameResponse("[{\"name_value\":\"unterminated".byteInputStream()) }
        rejects { HubEngine.parseCrtNameResponse("[{\"name_value\":\"x\\q\"}]".byteInputStream()) }
        rejects { HubEngine.parseCrtNameResponse("[]".byteInputStream(), 100001) }
    }
    test("crt.name sub fields retain all four sorted apex-scoped names") {
        val json = """[{"sub":"dashboard.t4xprotection.com"},{"sub":"superadmin.t4xprotection.com"},{"sub":"t4xprotection.com"},{"sub":"www.t4xprotection.com"}]"""
        check(HubEngine.parseCrtNameResponse(json.byteInputStream(), apexDomain = "t4xprotection.com") == listOf(
            "dashboard.t4xprotection.com", "superadmin.t4xprotection.com", "t4xprotection.com", "www.t4xprotection.com",
        ))
    }
    test("multi-megabyte CRT streaming, giant name values and hard early-stop caps") {
        val stream = ChunkStream(sequence {
            yield("[")
            repeat(2500) { i ->
                if (i > 0) yield(",")
                yield("{\"ignored\":\""); yield("x".repeat(8192)); yield("\",\"name_value\":\"*.host${i % 500}.example.com\"}")
            }
            yield("]")
        }.iterator())
        val names = HubEngine.parseCrtNameResponse(stream)
        check(names.size == 500 && names == names.sorted() && stream.bytesRead > 20_000_000)
        val giantString = ChunkStream(sequence {
            yield("[{\"name_value\":\"")
            repeat(55000) { yield("host$it.example.com\\n") }
            yield("\"}]")
        }.iterator())
        check(HubEngine.parseCrtNameResponse(giantString, 60000).size == 55000)
        val capped = ChunkStream(sequence {
            yield("[{\"name_value\":\"")
            repeat(100000) { yield("host$it.example.com\\n") }
            yield("\"}]")
        }.iterator())
        check(HubEngine.parseCrtNameResponse(capped, 10).size == 10 && capped.bytesRead < 20000)
        val overlong = ChunkStream(sequence { yield("[{\"name_value\":\""); repeat(2000) { yield("x".repeat(1000)) }; yield("\\nvalid.example.com\"}]") }.iterator())
        check(HubEngine.parseCrtNameResponse(overlong) == listOf("valid.example.com"))
    }
    test("CT source shapes normalize wildcards, case, trailing dots and apex scope before the cap") {
        val json = """[
            {"name_value":"*.example.com\napi.example.com\nAPI.EXAMPLE.COM.","common_name":"WWW.EXAMPLE.COM."},
            {"dns_names":["*.DNS.EXAMPLE.COM"],"subdomains":["Sub.Example.Com"],"domains":["Domains.Example.Com"]},
            {"domain":"Domain.Example.Com","subdomain":"Single.Example.Com","host":"Host.Example.Com","name":"Name.Example.Com"},
            {"fqdn":"FQDN.EXAMPLE.COM.","hostname":"*.Hostname.Example.Com","value":"Value.Example.Com"},
            "BARE.EXAMPLE.COM.", {"results":[{"sub":"Nested.Example.Com"}]},
            {"name_value":"badexample.com\nexample.com.evil.test\n*.elsewhere.test\n-bad.example.com\nhttps://example.com"},
            {"ignored":"ignored.example.com"}
        ]"""
        val expected = listOf("example.com", "api", "www", "dns", "sub", "domains", "domain", "single", "host", "name", "fqdn", "hostname", "value", "bare", "nested")
            .map { if (it.contains('.')) it else "$it.example.com" }.sorted()
        check(HubEngine.parseCrtNameResponse(json.byteInputStream(), apexDomain = "EXAMPLE.COM.") == expected)
        val lines = "{\"common_name\":\"*.WWW.EXAMPLE.COM.\"}\n{\"subdomains\":[\"API.EXAMPLE.COM\",\"api.example.com\"]}"
        check(HubEngine.parseCrtNameResponse(lines.byteInputStream(), apexDomain = "example.com") == listOf("api.example.com", "www.example.com"))
        check(HubEngine.parseCrtNameResponse("[\"foreign.test\",\"a.example.com\"]".byteInputStream(), 1, "example.com") == listOf("a.example.com"))
        rejects { HubEngine.parseCrtNameResponse("[]".byteInputStream(), apexDomain = "example.com/evil") }
    }
    test("CT fallback handles empty, failed, successful and cancelled sources without live networking") {
        fun lookup(first: String?, second: String?, expectedCalls: Int): List<String> {
            val calls = ArrayList<String>()
            val names = HubEngine.lookupCrtSubdomains(" EXAMPLE.COM. ", { false }) { endpoint, apex ->
                check(apex == "example.com")
                calls += endpoint
                val response = if (endpoint.startsWith("https://crt.name/")) first else second
                if (response == null) throw java.io.IOException("synthetic HTTP/network failure")
                HubEngine.parseCrtNameResponse(response.byteInputStream(), apexDomain = apex)
            }
            check(calls.size == expectedCalls)
            check(calls.first() == "https://crt.name/v1/search?apex=example.com")
            if (calls.size == 2) check(calls.last() == "https://crt.sh/?q=%25.example.com&output=json")
            return names
        }
        val hit = "[{\"name_value\":\"*.API.EXAMPLE.COM.\"}]"
        check(lookup(hit, null, 1) == listOf("api.example.com"))
        check(lookup(null, hit, 3) == listOf("api.example.com"))
        for (first in listOf("", "[]", "[\"unrelated.test\"]", "[\"bad name\"]"))
            check(lookup(first, hit, 2) == listOf("api.example.com"))
        check(lookup("[]", null, 3).isEmpty())
        check(lookup(null, "[]", 3).isEmpty())
        check(lookup("[]", "[]", 2).isEmpty())
        rejects { lookup(null, null, 4) }
        var calls = 0
        rejects { HubEngine.lookupCrtSubdomains("example.com", { true }) { _, _ -> calls++; emptyList() } }
        check(calls == 0)
        val cancelled = runCatching {
            HubEngine.lookupCrtSubdomains("example.com", { false }) { _, _ -> calls++; throw InterruptedException() }
        }.exceptionOrNull()
        check(cancelled is InterruptedException && calls == 1)
        rejects { HubEngine.lookupCrtSubdomains("example.com/path", { false }) { _, _ -> error("must not fetch") } }
    }
    test("CRT HTTP 200 primary names return without contacting crt.sh for text or JSON") {
        for (body in listOf("*.API.EXAMPLE.COM.\napi.example.com\nforeign.test\n",
            """[{"sub":"*.API.EXAMPLE.COM."},{"sub":"api.example.com"},{"sub":"foreign.test"}]""")) {
            val calls = ArrayList<String>()
            val names = HubEngine.lookupCrtSubdomains("example.com", { false }) { endpoint, apex ->
                calls += endpoint
                check(endpoint == "https://crt.name/v1/search?apex=example.com") { "Primary success must never query crt.sh" }
                // Production passes only HTTP 200 bodies to this parser; other statuses throw CrtHttpException.
                HubEngine.parseCrtNameResponse(body.byteInputStream(), apexDomain = apex)
            }
            check(calls.size == 1 && names == listOf("api.example.com"))
            rejects { (names as MutableList).add("mutated.example.com") }
        }
    }
    test("CRT non-200 primary statuses use only crt.sh fallback names") {
        for ((status, attempts) in listOf(204 to 1, 301 to 1, 404 to 1, 429 to 2, 502 to 2)) {
            val calls = ArrayList<String>()
            val names = HubEngine.lookupCrtSubdomains("example.com", { false }) { endpoint, apex ->
                calls += endpoint
                if (endpoint.startsWith("https://crt.name/")) throw HubEngine.CrtHttpException("crt.name", status)
                check(endpoint == "https://crt.sh/?q=%25.example.com&output=json")
                HubEngine.parseCrtNameResponse("""[{"name_value":"fallback.example.com"}]""".byteInputStream(), apexDomain = apex)
            }
            check(calls.size == attempts + 1 && names == listOf("fallback.example.com"))
        }
    }
    test("CRT timeout and transient 502 retry once, then fall back with bounded diagnostics") {
        var timeoutAttempts = 0
        val timeoutFallback = HubEngine.lookupCrtSubdomains("example.com", { false }) { endpoint, apex ->
            if (endpoint.startsWith("https://crt.name/")) {
                timeoutAttempts++
                throw java.net.SocketTimeoutException("Read timed out")
            }
            HubEngine.parseCrtNameResponse("[{\"name_value\":\"api.example.com\"}]".byteInputStream(), apexDomain = apex)
        }
        check(timeoutAttempts == 2 && timeoutFallback == listOf("api.example.com"))

        var badGatewayAttempts = 0
        val badGatewayFallback = HubEngine.lookupCrtSubdomains("example.com", { false }) { endpoint, apex ->
            if (endpoint.startsWith("https://crt.name/")) {
                badGatewayAttempts++
                throw HubEngine.CrtHttpException("crt.name", 502)
            }
            HubEngine.parseCrtNameResponse("[{\"name_value\":\"www.example.com\"}]".byteInputStream(), apexDomain = apex)
        }
        check(badGatewayAttempts == 2 && badGatewayFallback == listOf("www.example.com"))

        val error = runCatching {
            HubEngine.lookupCrtSubdomains("example.com", { false }) { endpoint, _ ->
                throw HubEngine.CrtHttpException(URI(endpoint).host, 502)
            }
        }.exceptionOrNull()
        check(error is java.io.IOException && error.message!!.startsWith("Certificate lookup failed:") && error.message!!.length <= 400)
    }
    test("CRT quota counts successful runner lookups and resets cleanly") {
        val quota = HubEngine.CrtLookupQuota(2)
        check(quota.used() == 0 && quota.tryAcquire() && quota.tryAcquire() && !quota.tryAcquire() && quota.used() == 2)
        quota.refund()
        check(quota.used() == 1 && quota.tryAcquire() && !quota.tryAcquire())
        quota.reset()
        check(quota.used() == 0 && quota.tryAcquire())
    }
    test("CRT primary and fallback each deduplicate and stop streaming at the retained cap") {
        for (emptyPrimary in listOf(false, true)) {
            val calls = ArrayList<String>()
            val stream = ChunkStream(sequence {
                repeat(100000) { yield("host${it / 2}.example.com\n") }
                yield("unread.example.com\n")
                // JNI checks growing chunks; allow bounded read-ahead while proving it never consumes the full tail.
                repeat(8192) { yield("x".repeat(1024) + "\n") }
                error("Parser must stop before the unread tail")
            }.iterator())
            val capped = HubEngine.lookupCrtSubdomains("example.com", { false }) { endpoint, apex ->
                calls += endpoint
                if (emptyPrimary && calls.size == 1) emptyList()
                else HubEngine.parseCrtNameResponse(stream, HubLimits.MAX_CRT_APP_NAMES, apex)
            }
            check(calls.size == (if (emptyPrimary) 2 else 1) && capped.size == HubLimits.MAX_CRT_APP_NAMES && capped == capped.sorted())
            check("unread.example.com" !in capped && stream.bytesRead < 8L * 1024 * 1024)
        }
    }
    test("CRT input cap counts UTF-8 bytes even inside discarded strings") {
        val stream = ChunkStream(sequence {
            yield("{\"ignored\":\"")
            repeat(8193) { yield("é".repeat(4096)) }
            yield("\"}")
        }.iterator())
        rejects { HubEngine.parseCrtNameResponse(stream) }
        check(stream.bytesRead <= 64L * 1024 * 1024 + 1)
    }
    test("regex compilation, capture validation, deduplication and finding limit") {
        check(parse(regexJson()).regexRules.single().group == 1)
        rejects { parse(regexJson("[")) }; rejects { parse(regexJson("(a)", 2)) }
        val rules = JsonArray().apply { repeat(64) { add(ruleJson("fixture$it")) } }
        check(parse(regexJson().apply { add("regex_rules", rules) }).regexRules.size == 64)
        rejects { parse(regexJson().apply { add("regex_rules", rules.deepCopy().apply { add(ruleJson("extra")) }) }) }
        val findings = HubEngine.runRegexExtract("fixture.js", "/api/users /api/orders /api/users", parse(regexJson()).regexRules)
        check(findings.map { it.value } == listOf("users", "orders") && findings.first().offset == 5 && findings.all { it.sourceName == "fixture.js" })
        val many = (0..3000).joinToString(" ") { "id$it" }
        check(HubEngine.runRegexExtract("fixture", many, listOf(RegexRule("IDs", "id[0-9]+"))).size == 2000)
        check(HubEngine.runRegexExtract("fixture", "aaa", listOf(RegexRule("Empty", "(?:)"))).isEmpty())
        rejects { HubEngine.runRegexExtract("fixture", "a".repeat(10000) + "!", listOf(RegexRule("Adversarial", "(a+)+$"))) }
        rejects { HubEngine.runRegexExtract("fixture", "x".repeat(HubLimits.MAX_REGEX_CONTENT_CHARS + 1), listOf(RegexRule("x", "x"))) }
        Thread.currentThread().interrupt()
        try {
            rejects { HubEngine.runRegexExtract("fixture", "x", listOf(RegexRule("x", "x"))) }
            rejects { HubEngine.parseCrtNameResponse("[]".byteInputStream()) }
        } finally { Thread.interrupted() }
    }
    test("website script sources resolve, deduplicate, cap and retain inline blocks") {
        val html = """
            <script src="/assets/app.js"></script>
            <script defer src='../shared/lib.js?v=1'></script>
            <script src='/assets/app.js'></script>
            <script src='https://cdn.example.org/vendor.js'></script>
            <script>const inlineEndpoint = '/api/inline';</script>
            <script type="module">export const tokenName = 'inline-module';</script>
            <script src="javascript:alert(1)"></script>
            <script src="//evil.example/a.js"></script>
        """.trimIndent()
        val urls = HubEngine.extractScriptUrls(html, "https://www.example.com/pages/home.html")
        check(urls == listOf(
            "https://www.example.com/assets/app.js",
            "https://www.example.com/shared/lib.js?v=1",
            "https://cdn.example.org/vendor.js",
            "https://evil.example/a.js",
        )) { urls }
        check(HubEngine.extractInlineScripts(html) == listOf("const inlineEndpoint = '/api/inline';", "export const tokenName = 'inline-module';"))
        val many = (1..30).joinToString("") { "<script src='/s$it.js'></script>" }
        check(HubEngine.extractScriptUrls(many, "https://example.com/", 25).size == 25)
        rejects { HubEngine.extractScriptUrls("", "https://example.com/", 26) }
    }
    test("bare-origin script resolution preserves authority and normalizes the empty path before queries") {
        val html = "<script src='main.js'></script><script src='/assets/app.js'></script>"
        val expected = listOf("https://t4xprotection.com/main.js", "https://t4xprotection.com/assets/app.js")
        for (base in listOf("https://t4xprotection.com", "https://t4xprotection.com/", "https://t4xprotection.com?next=%2Fpath")) {
            val urls = HubEngine.extractScriptUrls(html, base)
            check(urls == expected) { urls }
            check(urls.none { "t4xprotection.commain.js" in it })
        }
        check(HubEngine.normalizeHttpUrl("https://t4xprotection.com") == "https://t4xprotection.com/")
        check(HubEngine.normalizeHttpUrl("https://example.com:8443?x=%2F") == "https://example.com:8443/?x=%2F")
        check(HubEngine.normalizeHttpUrl("https://example.com/a%2Fb?x=%2F") == "https://example.com/a%2Fb?x=%2F")
        val unsafe = listOf("file:///local.js", "data:text/javascript,alert(1)", "javascript:alert(1)", "https://user@example.com/a.js")
            .joinToString("") { "<script src='$it'></script>" }
        check(HubEngine.extractScriptUrls(unsafe, "https://t4xprotection.com").isEmpty())
    }
    test("History JavaScript classification uses MIME or decoded path but never CONNECT") {
        for (mime in listOf("application/javascript", "text/javascript", "APPLICATION/ECMASCRIPT; charset=utf-8")) {
            check(HubEngine.isJavaScriptCapture("GET", "https://example.com/source", mime, null))
            check(HubEngine.isJavaScriptCapture("GET", "https://example.com/source", "text/plain", mime))
        }
        for (path in listOf("app.js?v=1", "app.mjs", "app.CJS#section", "app.%6As?x=1#fragment", "app%2EJS")) {
            check(HubEngine.isJavaScriptCapture("get", "https://example.com/$path", "text/plain", null))
        }
        for (method in listOf("CONNECT", "connect", "CoNnEcT")) {
            check(!HubEngine.isJavaScriptCapture(method, "https://example.com/app.js", "application/javascript", "text/javascript"))
        }
        for ((path, mime) in listOf("/index.html" to "text/html", "/logo.png" to "image/png",
            "/page?file=app.js" to "text/plain", "/page#app.mjs" to "text/plain", "/app.js/map" to "text/plain")) {
            check(!HubEngine.isJavaScriptCapture("GET", "https://example.com$path", mime, null))
        }
        check(!HubEngine.isJavaScriptCapture("GET", "invalid%url.js", "text/plain", null))
    }
    test("History JavaScript UTF-8, gzip magic, deflate and invalid-compression fallback") {
        val source = "const message = 'Hello, café 世界';\n"
        val bytes = source.toByteArray(Charsets.UTF_8)
        check(HubEngine.decodeJsResponseBytes(bytes, null) == source)
        check(HubEngine.decodeJsResponseBytes(bytes, "identity") == source)
        check(HubEngine.decodeJsResponseBytes(bytes, "gzip") == source)
        check(HubEngine.decodeJsResponseBytes(bytes, "deflate") == source)
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
        for (encoding in listOf(null, "gzip", " GZip ", "x-gzip")) check(HubEngine.decodeJsResponseBytes(gzip, encoding) == source)
        for (raw in listOf(false, true)) {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, raw)
            val compressed = try {
                ByteArrayOutputStream().also { out -> DeflaterOutputStream(out, deflater).use { it.write(bytes) } }.toByteArray()
            } finally { deflater.end() }
            check(HubEngine.decodeJsResponseBytes(compressed, "DEFLATE") == source)
        }
        val invalid = byteArrayOf(0x1f, 0x8b.toByte(), 0)
        check(HubEngine.decodeJsResponseBytes(invalid, null) == invalid.toString(Charsets.UTF_8))
        check(HubEngine.decodeJsResponseBytes(byteArrayOf(), "gzip").isEmpty())
    }
    test("History JavaScript decompression and plain text cannot exceed 1 MiB even with a larger caller limit") {
        val cap = 1_048_576
        val large = "x".repeat(cap * 4).toByteArray()
        val gzip = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(large) } }.toByteArray()
        val deflate = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(large) } }.toByteArray()
        for ((bytes, encoding) in listOf(large to null, gzip to "gzip", deflate to "deflate", large to "gzip")) {
            check(HubEngine.decodeJsResponseBytes(bytes, encoding) == "x".repeat(cap))
            check(HubEngine.decodeJsResponseBytes(bytes, encoding, Int.MAX_VALUE).length == cap)
            check(HubEngine.decodeJsResponseBytes(bytes, encoding, 17) == "x".repeat(17))
            check(HubEngine.decodeJsResponseBytes(bytes, encoding, 0).isEmpty())
        }
        val unicode = "é".repeat(cap).toByteArray(Charsets.UTF_8)
        check(HubEngine.decodeJsResponseBytes(unicode, null) == "é".repeat(cap / 2))
        rejects { HubEngine.decodeJsResponseBytes(large, null, -1) }
        Thread.currentThread().interrupt()
        try { rejects { HubEngine.decodeJsResponseBytes(gzip, "gzip") } }
        finally { Thread.interrupted() }
    }
    test("html_app bridge request limits reject oversized or unsafe calls") {
        HubEngine.validateHtmlAppBridgeRequest("POST", "https://example.com/api", "{\"Accept\":\"application/json\"}", "body")
        rejects { HubEngine.validateHtmlAppBridgeRequest("G\nET", "https://example.com/", "{}", "") }
        rejects { HubEngine.validateHtmlAppBridgeRequest("GET", "https://user@example.com/", "{}", "") }
        rejects { HubEngine.validateHtmlAppBridgeRequest("POST", "https://example.com/", "x".repeat(HubLimits.MAX_HTML_BRIDGE_HEADERS_BYTES + 1), "") }
        rejects { HubEngine.validateHtmlAppBridgeRequest("POST", "https://example.com/", "{}", "x".repeat(HubLimits.MAX_HTML_BRIDGE_REQUEST_BYTES + 1)) }
        check(HubLimits.MAX_HTML_BRIDGE_RESPONSE_BYTES == 512 * 1024 &&
            HubLimits.MAX_HTML_BRIDGE_RESPONSE_HEADERS_BYTES == 32 * 1024 &&
            HubLimits.MAX_HTML_BRIDGE_HTTP_CALLS == 25 && HubLimits.MAX_CRT_APP_CALLS == 20 &&
            HubLimits.MAX_CRT_APP_NAMES == 50_000)
    }
    test("loopback HTTP probes match statuses, cap snippets, pace, cancel and never follow redirects") {
        val requested = ArrayList<String>()
        Fixture { exchange ->
            synchronized(requested) { requested += exchange.requestURI.path }
            when (exchange.requestURI.path) {
                "/admin" -> exchange.respond(200, "a".repeat(5000))
                "/missing" -> exchange.respond(404, "not found")
                "/redirect" -> { exchange.responseHeaders.add("Location", "/unexpected"); exchange.respond(302, "redirect") }
                else -> exchange.respond(401, "auth required")
            }
        }.use { fixture ->
            val hits = ArrayList<ProbeHit>(); val progress = ArrayList<Triple<Int, Int, Int>>(); val started = System.nanoTime()
            HubEngine.runHttpProbe(fixture.url, listOf("/admin", "/missing", "/redirect", "/private"), setOf(200, 302, 401), { false }, { hits += it },
                { checked, total, count -> progress += Triple(checked, total, count) })
            check(hits.map { it.status } == listOf(200, 302, 401) && hits.first().snippet.length == 4096 && hits.last().snippet == "auth required")
            check(hits.first().responseSize == 5000L && hits.first().responseSizeIsDeclared)
            check(progress.last() == Triple(4, 4, 3) && progress.size == 4)
            check(hits.all { it.url.startsWith(fixture.url) } && System.nanoTime() - started >= 300_000_000L)
            check(synchronized(requested) { requested.toList() } == listOf("/admin", "/missing", "/redirect", "/private"))
            var cancelled = true
            HubEngine.runHttpProbe(fixture.url, listOf("/no-request"), setOf(200), { cancelled }, { error("Cancelled callback") })
            cancelled = false; var count = 0
            HubEngine.runHttpProbe(fixture.url, listOf("/admin", "/no-request"), setOf(200), { cancelled }, { count++; cancelled = true })
            check(count == 1 && synchronized(requested) { "/no-request" !in requested })
        }
        rejects { HubEngine.runHttpProbe("file:///etc/passwd", listOf("/"), setOf(200), { false }, {}) }
        rejects { HubEngine.runHttpProbe("http://127.0.0.1", listOf("//remote.test/"), setOf(200), { false }, {}) }
        Fixture { exchange -> check(exchange.requestMethod == "HEAD"); exchange.respond(200) }.use { fixture ->
            val hits = ArrayList<ProbeHit>()
            val head = parse(probeJson().apply { addProperty("method", "HEAD"); add("paths", strings("/health")) })
            HubEngine.runHttpProbe(fixture.url, head, { false }, { hits += it })
            check(hits.single().snippet.isEmpty())
        }
    }
    test("only the four lean built-ins parse with clean icons and exact starter counts") {
        val files = File("assets/hub").walkTopDown().filter { it.extension == "t4x" }.toList()
        check(files.size == 4)
        val modules = files.map { file -> HubEngine.parseModule(file.readText(), true).also {
            check(file.nameWithoutExtension == it.id && it.author == "Tausif Zaman" &&
                it.version == (if (it.id == "owasp-sqli") "1.0.0" else "1.1.0") && it.builtIn && it.iconSvg != null)
        } }
        check(modules.map { it.id }.toSet() == setOf("subdomain-finder", "js-analyzer", "owasp-sqli", "t4x-module-guide"))
        check(modules.groupingBy { it.section }.eachCount() == mapOf(HubSection.TOOLS to 2, HubSection.PAYLOADS to 1, HubSection.WIKI to 1))
        check(modules.single { it.id == "owasp-sqli" }.payloads.size == 30)
        val js = modules.single { it.id == "js-analyzer" }
        check(js.engine == ToolEngine.HTML_APP && js.regexRules.isEmpty())
        for (fragment in listOf("Website Crawl", "JS URL List", "Paste Raw JS", "From History", "analyzeCode",
                "window.T4x.httpRequest", "window.T4x.listHistoryJs", "window.T4x.readHistoryJsBody",
                "window.T4x.toRepeater", "window.T4x.saveTextFile", "connect-src 'none'")) check(fragment in js.htmlContent!!)
        val subdomains = modules.single { it.id == "subdomain-finder" }
        check(subdomains.engine == ToolEngine.HTML_APP)
        val html = subdomains.htmlContent!!
        for (fragment in listOf("PAGE_SIZE=200", "MAX_NAMES=50000", "window.T4x.fetchCrtSubdomains", "window.T4x.saveTextFile", "response.truncated", "results may be truncated", "replaceChildren", "connect-src 'none'")) check(fragment in html)
        check("innerHTML" !in html && "fetch(" !in html)
        // Every full schema template in both guides must be importable, not illustrative broken JSON.
        val guides = listOf(File("T4X_MODULE_GUIDE.md").readText(), modules.single { it.id == "t4x-module-guide" }.contentMd)
        for (guide in guides) {
            val templates = Regex("```json\\s*([\\s\\S]*?)```").findAll(guide).map { it.groupValues[1].trim() }.filter { "t4x-module-v1" in it }.toList()
            check(templates.size == 5)
            templates.forEach { HubEngine.parseModule(it, false) }
        }
    }
    test("store-only ffuf module uses strict html_app schema and stays below 120 KiB") {
        val file = File("store/tools/ffuf-fuzzer.t4x")
        check(file.length() < 120 * 1024)
        val module = HubEngine.parseModule(file.readText(), false)
        check(module.id == "ffuf-fuzzer" && module.section == HubSection.TOOLS && module.engine == ToolEngine.HTML_APP && !module.builtIn)
        check(!File("assets/hub/tools/ffuf-fuzzer.t4x").exists())
        for (token in listOf("PAGE_SIZE=100", "window.T4x.fuzz", "pickWordlistFile", "getAppInfo", "draftToRepeater", "saveTextFile",
            "raft-medium-directories.txt", "releases/latest", "replaceChildren", "Cloudflare / WAF / Rate-Limit")) check(token in module.htmlContent!!)
        check("innerHTML" !in module.htmlContent!! && "fetch(" !in module.htmlContent!!)
    }
    test("fuzz wordlist streaming deduplicates comments and bounds bytes lines previews and long lines") {
        val parsed = HubEngine.readFuzzWordlist("\uFEFFadmin\n# ignored\n\n admin \r\napi/users\n".byteInputStream())
        check(parsed.words == listOf("admin", "api/users") && !parsed.truncated)
        val longLine = ChunkStream(sequence { repeat(7000) { yield("x".repeat(1024)) }; yield("\nnever\n") }.iterator())
        check(HubEngine.readFuzzWordlist(longLine).let { it.words.isEmpty() && it.truncated })
        check(longLine.bytesRead == HubLimits.MAX_FUZZ_WORDLIST_BYTES.toLong())
        val many = ChunkStream((0..100005).asSequence().map { "word$it\n" }.iterator())
        check(HubEngine.readFuzzWordlist(many).let { it.words.size == 100000 && it.truncated })
        check(HubEngine.readFuzzWordlist(("x".repeat(3000) + "\nvalid\n").byteInputStream()).let { it.words == listOf("valid") && it.truncated })
        val filtered = HubEngine.readFuzzWordlist(("good\n" + "x".repeat(HubLimits.MAX_FUZZ_WORD_CHARS + 1) + "\n" + "bad\u0001word\n").byteInputStream())
        check(filtered.words == listOf("good") && filtered.skippedWords == 2 && filtered.truncated)
        rejects { HubEngine.readFuzzWordlist("admin\n".byteInputStream(), FuzzCancellation().apply { cancel() }) }
    }
    test("fuzz config validates scope framing payload bounds merges and clamps controls") {
        fun config() = JsonObject().apply { addProperty("url", "https://example.test"); add("words", strings("admin", "admin", " api ")) }
        val parsed = HubEngine.parseFuzzConfig(config().apply { addProperty("threads", 999); addProperty("delayMs", 9999); addProperty("maxDepth", 99) }.toString(), listOf("file", "admin"))
        check(parsed.words == listOf("file", "admin", "api") && parsed.threads == 24 && parsed.delayMs == 2000 && parsed.maxDepth == 3)
        val invalid = JsonObject().apply { addProperty("url", "https://example.test"); add("words", strings("valid", "x".repeat(HubLimits.MAX_FUZZ_WORD_CHARS + 1), "bad\u0001word")) }
        check(HubEngine.parseFuzzConfig(invalid.toString(), listOf("also-valid", "\u0002bad")).let {
            it.words == listOf("also-valid", "valid") && it.skippedWords == 3 && it.truncated
        })
        check(parsed.url == "https://example.test/FUZZ")
        check(HubEngine.parseFuzzConfig(config().apply { addProperty("threads", -1); addProperty("delayMs", -1); addProperty("maxDepth", -1) }.toString()).let { it.threads == 1 && it.delayMs == 0 && it.maxDepth == 1 })
        for (url in listOf("file:///tmp/test", "https://user:secret@example.test/FUZZ", "https://FUZZ.example.test/", "https://example.test/#FUZZ"))
            rejects { HubEngine.parseFuzzConfig(config().apply { addProperty("url", url) }.toString()) }
        for (method in listOf("DELETE", "PATCH", "CONNECT", "G\nET")) rejects { HubEngine.parseFuzzConfig(config().apply { addProperty("method", method) }.toString()) }
        rejects { HubEngine.parseFuzzConfig(config().apply { addProperty("body", "GET body") }.toString()) }
        for ((name, value) in listOf("Host" to "evil.test", "X-Test" to "bad\r\nInjected: 1")) rejects {
            HubEngine.parseFuzzConfig(config().apply { add("headers", JsonObject().apply { addProperty(name, value) }) }.toString())
        }
        val words = JsonArray().apply { repeat(100000) { add("w$it") } }
        check(HubEngine.parseFuzzConfig(config().apply { add("words", words) }.toString()).words.size == 100000)
        rejects { HubEngine.parseFuzzConfig(config().apply { add("words", words.deepCopy().apply { add("overflow") }) }.toString()) }
        val expanded = HubEngine.runFuzz(FuzzConfig("http://127.0.0.1/" + "FUZZ".repeat(700),
            listOf("x".repeat(HubLimits.MAX_FUZZ_WORD_CHARS)), autoCalibrate = false))
        check(expanded.totalSent == 1 && expanded.errorCount == 1 && expanded.hits.isEmpty())
    }
    test("loopback fuzz replaces URL headers body preserves methods and computes streaming metrics") {
        Fixture { exchange ->
            check(exchange.requestMethod == "POST" && exchange.requestURI.rawPath == "/api/admin")
            check(exchange.requestHeaders.getFirst("X-Word") == "admin" && exchange.requestHeaders.getFirst("Cookie") == "test=admin")
            check(exchange.requestHeaders.getFirst("Authorization") == "Bearer admin")
            check(exchange.requestHeaders.getFirst("User-Agent") == "fixture-admin")
            check(exchange.requestBody.readBytes().toString(Charsets.UTF_8) == "value=admin")
            exchange.responseHeaders.add("Location", "/destination")
            exchange.respond(200, "one two\nthree\n")
        }.use { fixture ->
            val config = FuzzConfig(fixture.url + "/api/FUZZ", listOf("admin"), "POST",
                mapOf("X-Word" to "FUZZ", "Cookie" to "test=FUZZ", "Authorization" to "Bearer FUZZ", "User-Agent" to "fixture-FUZZ"), "value=FUZZ", autoCalibrate = false)
            val result = HubEngine.runFuzz(config)
            val hit = result.hits.single()
            check(result.ok && result.totalSent == 1 && result.errorCount == 0 && hit.word == "admin")
            check(hit.length == 14 && hit.words == 3 && hit.lines == 2 && hit.location == "/destination" && hit.durationMs >= 0)
        }
        Fixture { it.respond(200, "x".repeat(100000)) }.use { fixture ->
            val hit = HubEngine.runFuzz(FuzzConfig(fixture.url, listOf("large"), autoCalibrate = false)).hits.single()
            check(hit.length == 65536 && hit.words == 1 && hit.lines == 1)
        }
        Fixture { it.respond(200, "one two") }.use { fixture ->
            val c = FuzzConfig(fixture.url, listOf("path"), autoCalibrate = false)
            for (filtered in listOf(c.copy(filterCodes = setOf(200)), c.copy(filterSizes = setOf(7)), c.copy(filterWords = setOf(2))))
                check(HubEngine.runFuzz(filtered).hits.isEmpty())
            check(HubEngine.runFuzz(c.copy(method = "HEAD")).hits.single().length == 0)
        }
    }
    test("loopback fuzz calibrates soft 404 wildcards and detects 429 Cloudflare and network failures") {
        Fixture { exchange ->
            when (exchange.requestURI.path) {
                "/real" -> exchange.respond(200, "real endpoint with more words")
                else -> exchange.respond(200, "soft missing")
            }
        }.use { fixture ->
            val result = HubEngine.runFuzz(FuzzConfig(fixture.url + "/FUZZ", listOf("missing", "real")))
            check(result.totalSent == 4 && result.hits.single().word == "real")
            check(result.calibratedBaseline?.let { it.calibratedStatus == 200 && it.calibratedLength == 12 && it.calibratedWords == 2 } == true)
        }
        Fixture { exchange ->
            when (exchange.requestURI.path) {
                "/rate" -> exchange.respond(429, "slow down")
                "/challenge" -> { exchange.responseHeaders.add("cf-mitigated", "challenge"); exchange.respond(403, "denied") }
                else -> exchange.respond(503, "Attention Required! | Cloudflare / Just a moment...")
            }
        }.use { fixture ->
            val result = HubEngine.runFuzz(FuzzConfig(fixture.url, listOf("rate", "challenge", "cloud"), autoCalibrate = false))
            check(result.totalSent == 3 && result.rateLimitCount == 1 && result.wafDetected && result.wafHint.contains("Cloudflare") && result.errorCount == 0)
        }
        val closed = Fixture { it.respond(200) }.use { it.url }
        val failed = HubEngine.runFuzz(FuzzConfig(closed, listOf("error"), autoCalibrate = false))
        check(failed.errorCount == 1 && failed.hits.isEmpty() && failed.wafHint.contains("Network"))
    }
    test("loopback fuzz recurses only directory hits to maxDepth and adds clean extensions") {
        val paths = java.util.Collections.synchronizedList(ArrayList<String>())
        Fixture { exchange ->
            paths.add(exchange.requestURI.path)
            exchange.respond(200, "directory")
        }.use { fixture ->
            val result = HubEngine.runFuzz(FuzzConfig(fixture.url + "/FUZZ", listOf("dir"), autoCalibrate = false,
                recursive = true, maxDepth = 3, extensions = listOf(".php", "json")))
            check(result.totalSent == 12 && result.hits.maxOf { it.depth } == 3)
            check("/dir/dir/dir/dir" in paths && "/dir.php/dir" !in paths && paths.none { "..php" in it })
            check(paths.count { it.endsWith(".php") } == 4 && paths.count { it.endsWith(".json") } == 4)
        }
    }
    test("fuzz fixed daemon workers enforce clamps concurrency pacing budgets hits and teardown") {
        for ((requested, expected) in listOf(-5 to 1, 99 to 24)) {
            val entered = java.util.concurrent.CountDownLatch(expected)
            val active = AtomicInteger(); val peak = AtomicInteger()
            val result = HubEngine.runFuzzWithTransport(FuzzConfig("http://127.0.0.1/FUZZ", (1..48).map { "w$it" },
                threads = requested, autoCalibrate = false)) { c, url, word, depth, token ->
                check(c.threads == expected && Thread.currentThread().isDaemon && Thread.currentThread().name == "t4xsuite-fuzz-worker")
                peak.accumulateAndGet(active.incrementAndGet(), ::maxOf); entered.countDown()
                check(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)); token.check(); active.decrementAndGet()
                FuzzHit(url, word, depth, 200, 2, 1, 1, 0, "") to false
            }
            check(peak.get() == expected && result.totalSent == 48)
        }
        val calls = AtomicInteger()
        val capped = HubEngine.runFuzzWithTransport(FuzzConfig("http://127.0.0.1/FUZZ", (1..100000).map { "w$it" },
            threads = 24, recursive = true, maxDepth = 3, extensions = listOf("php"))) { _, url, word, depth, _ ->
            calls.incrementAndGet(); FuzzHit(url, word, depth, if (word == "t4x_cal") 404 else 200, 1, 1, 1, 0, "") to false
        }
        check(capped.totalSent == 100000 && calls.get() == 100000 && capped.truncated && capped.hits.size == 2500)
        val pacedAt = ArrayList<Long>()
        HubEngine.runFuzzWithTransport(FuzzConfig("http://127.0.0.1/FUZZ", listOf("a", "b"), threads = 1,
            delayMs = 90, autoCalibrate = false)) { _, url, word, depth, _ ->
            pacedAt.add(System.nanoTime()); FuzzHit(url, word, depth, 200, 0, 0, 0, 0, "") to false
        }
        check(pacedAt[1] - pacedAt[0] >= 80_000_000)
        Thread.getAllStackTraces().keys.filter { it.name == "t4xsuite-fuzz-worker" }.forEach { it.join(1000); check(!it.isAlive) }
    }
    test("loopback cancellation signals promptly and coordinator closes an in-flight response") {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            Fixture { exchange ->
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write("waiting ".toByteArray()); exchange.responseBody.flush()
                entered.countDown(); release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                try { exchange.responseBody.write("done".toByteArray()) } catch (_: java.io.IOException) { }
            }.use { fixture ->
                val token = FuzzCancellation()
                val run = executor.submit<FuzzResult> { HubEngine.runFuzz(FuzzConfig(fixture.url, listOf("slow", "unsent"), threads = 1, autoCalibrate = false), token) }
                check(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
                val start = System.nanoTime()
                val cancel = executor.submit { token.cancel() }
                try {
                    cancel.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
                    check(token.isCancelled && System.nanoTime() - start < 1_500_000_000L)
                    // JVM disconnect can wait for the response read lock. This
                    // fixture releases its read after three seconds.
                    val result = run.get(5, java.util.concurrent.TimeUnit.SECONDS)
                    check(result.cancelled && result.totalSent == 1)
                } finally { release.countDown() }
            }
            val token = FuzzCancellation().apply { cancel() }
            check(HubEngine.runFuzz(FuzzConfig("http://127.0.0.1/FUZZ", listOf("never")), token).totalSent == 0)
            Thread.getAllStackTraces().keys.filter { it.name == "t4xsuite-fuzz-worker" }.forEach { it.join(1000); check(!it.isAlive) }
        } finally { release.countDown(); executor.shutdownNow() }
    }
    println("PASS $passed Hub JVM groups (pure engine, streaming/loopback fixtures; no Android/device claims)")
}

fun main() = runTests()
